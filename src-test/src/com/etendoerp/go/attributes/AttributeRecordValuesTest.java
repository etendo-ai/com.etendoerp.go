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
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.codehaus.jettison.json.JSONObject;
import org.hibernate.Session;
import org.hibernate.query.Query;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.ad.ui.Window;
import org.openbravo.model.common.enterprise.Organization;

import com.etendoerp.go.schemaforge.MessageKeyedException;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.ETGOAttrDefOption;
import com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFSpec;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;

/**
 * The custom fields of one record, read and written as one unit: the request and error contract of
 * {@code docs/product-attributes.md} ("One record's custom fields"), merge semantics ({@code null} deletes, omitted
 * keys are untouched), all-or-nothing validation, and the answer body. The DAL and the window/record resolution are
 * mocked; client isolation, the draft rule and the single transaction on real data are
 * {@code AttributeRecordValuesIntegrationTest}.
 *
 * @covers com.etendoerp.go.attributes.AttributeRecordValues
 * @covers com.etendoerp.go.attributes.AttributeRecordTarget
 * @covers com.etendoerp.go.attributes.CustomFieldMandatory
 */
public class AttributeRecordValuesTest {

  private static final String OWN_CLIENT = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
  private static final String RECORD_ID = "RRRRRRRRRRRRRRRRRRRRRRRRRRRRRRRR";
  private static final String SPEC_ID = "SSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSS";
  private static final String FILTER = "e.salesTransaction = true";
  private static final List<String> ORGS = List.of("O1", "O2");
  private static final String TEXT_DEF = "DEF_TEXT";
  private static final String NUMBER_DEF = "DEF_NUMBER";
  private static final String DATE_DEF = "DEF_DATE";
  private static final String LIST_DEF = "DEF_LIST";

  private MockedStatic<OBDal> dalStatic;
  private MockedStatic<OBContext> contextStatic;
  private MockedStatic<CustomFieldTargets> targets;
  private MockedStatic<AttributeTargetResolver> resolver;
  private MockedStatic<NeoAccessHelper> access;
  private MockedStatic<NeoMessageText> messages;
  private MockedStatic<OBProvider> providerStatic;
  private MockedStatic<ModelProvider> modelProvider;

  /** The length of ETGO_ATTR_RECORD_VALUE.VALUE_TEXT, as the model reports it. */
  private static final int TEXT_COLUMN_LENGTH = 2000;

  private OBDal dal;
  private final Query<ETGOAttrDef> windowQuery = query();
  private final Query<ETGOAttrDef> gridQuery = query();
  private final Query<ETGOAttrDefOption> optionQuery = query();
  private final Query<ETGOAttrRecordValue> valueQuery = query();

  private final List<ETGOAttrDef> windowDefinitions = new ArrayList<>();
  private final List<ETGOAttrDef> gridDefinitions = new ArrayList<>();
  private final List<ETGOAttrDefOption> options = new ArrayList<>();
  private final List<ETGOAttrRecordValue> storedValues = new ArrayList<>();
  private final List<ETGOAttrRecordValue> created = new ArrayList<>();
  private final List<Object[]> lookups = new ArrayList<>();
  private final List<String> accessChecks = new ArrayList<>();

  private final SFSpec spec = mock(SFSpec.class);
  private final Table table = mock(Table.class);
  private final BaseOBObject targetRecord = mock(BaseOBObject.class);
  private final Client recordClient = mock(Client.class);
  private final Organization recordOrg = mock(Organization.class);

  private BaseOBObject filteredRecord = targetRecord;
  private BaseOBObject unfilteredRecord = targetRecord;
  private boolean editable = true;
  private boolean windowAccess = true;
  private int flushes;
  private int flushesAtLastLookup = -1;
  private boolean saved;
  private RuntimeException failFlushAfterSave;

  @SuppressWarnings("unchecked")
  private static <T> Query<T> query() {
    return mock(Query.class);
  }

  @Before
  @SuppressWarnings("unchecked")
  public void wire() {
    Window window = mock(Window.class);
    when(window.getId()).thenReturn("WINDOW");
    when(spec.getId()).thenReturn(SPEC_ID);
    when(spec.getName()).thenReturn("sales-order");
    when(spec.getADWindow()).thenReturn(window);
    when(table.getId()).thenReturn("259");
    when(targetRecord.getId()).thenReturn(RECORD_ID);
    when(targetRecord.get("client")).thenReturn(recordClient);
    when(targetRecord.get("organization")).thenReturn(recordOrg);

    when(windowQuery.list()).thenAnswer(i -> windowDefinitions);
    when(gridQuery.list()).thenAnswer(i -> gridDefinitions);
    when(optionQuery.list()).thenAnswer(i -> options);
    when(valueQuery.list()).thenAnswer(i -> storedValues);

    Session session = mock(Session.class);
    when(session.createQuery(anyString(), any(Class.class))).thenAnswer(i -> {
      String hql = i.getArgument(0);
      if (hql.contains("ETGO_Attr_Def_Option")) {
        return optionQuery;
      }
      if (hql.contains("ETGO_Attr_Record_Value")) {
        return valueQuery;
      }
      return hql.contains("d.active = true") ? gridQuery : windowQuery;
    });
    dal = mock(OBDal.class);
    when(dal.getSession()).thenReturn(session);
    doAnswer(i -> {
      flushes++;
      if (saved && failFlushAfterSave != null) {
        throw failFlushAfterSave;
      }
      return null;
    }).when(dal).flush();
    doAnswer(i -> {
      saved = true;
      return null;
    }).when(dal).save(any());
    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);

    Client ownClient = mock(Client.class);
    when(ownClient.getId()).thenReturn(OWN_CLIENT);
    OBContext context = mock(OBContext.class);
    when(context.getCurrentClient()).thenReturn(ownClient);
    when(context.getReadableOrganizations()).thenReturn(ORGS.toArray(new String[0]));
    contextStatic = mockStatic(OBContext.class);
    contextStatic.when(OBContext::getOBContext).thenReturn(context);

    messages = mockStatic(NeoMessageText.class);
    messages.when(() -> NeoMessageText.text(anyString(), any(Object[].class)))
        .thenAnswer(i -> i.getArgument(0));

    targets = mockStatic(CustomFieldTargets.class);
    targets.when(() -> CustomFieldTargets.isAllowed("sales-order")).thenReturn(true);
    targets.when(() -> CustomFieldTargets.spec("sales-order")).thenReturn(spec);
    targets.when(() -> CustomFieldTargets.header(spec)).thenReturn(mock(SFEntity.class));
    targets.when(() -> CustomFieldTargets.table(spec)).thenReturn(table);
    targets.when(() -> CustomFieldTargets.windowFilter(any(SFSpec.class))).thenReturn(FILTER);
    targets.when(() -> CustomFieldTargets.windowNotAllowed(anyInt())).thenCallRealMethod();
    targets.when(() -> CustomFieldTargets.lock("sales-order")).thenReturn(CustomFieldLock.DOCUMENT);

    access = mockStatic(NeoAccessHelper.class);
    access.when(() -> NeoAccessHelper.hasWindowAccess(anyString(), anyString())).thenAnswer(i -> {
      accessChecks.add(i.getArgument(1));
      return windowAccess;
    });

    resolver = mockStatic(AttributeTargetResolver.class);
    resolver.when(AttributeTargetResolver::readableOrganizations).thenReturn(ORGS);
    resolver.when(() -> AttributeTargetResolver.findTargetRecord(any(), any(), any(), any(), any()))
        .thenAnswer(i -> {
          lookups.add(i.getArguments());
          flushesAtLastLookup = flushes;
          return i.getArgument(4) == null ? unfilteredRecord : filteredRecord;
        });
    resolver.when(() -> AttributeTargetResolver.isEditable(any(), any())).thenAnswer(i -> editable);

    OBProvider provider = mock(OBProvider.class);
    when(provider.get(ETGOAttrRecordValue.class)).thenAnswer(i -> {
      ETGOAttrRecordValue row = mock(ETGOAttrRecordValue.class);
      created.add(row);
      return row;
    });
    providerStatic = mockStatic(OBProvider.class);
    providerStatic.when(OBProvider::getInstance).thenReturn(provider);

    Property textColumn = mock(Property.class);
    when(textColumn.getFieldLength()).thenReturn(TEXT_COLUMN_LENGTH);
    Entity valueEntity = mock(Entity.class);
    when(valueEntity.getProperty(ETGOAttrRecordValue.PROPERTY_TEXTVALUE)).thenReturn(textColumn);
    ModelProvider model = mock(ModelProvider.class);
    when(model.getEntity(ETGOAttrRecordValue.ENTITY_NAME)).thenReturn(valueEntity);
    modelProvider = mockStatic(ModelProvider.class);
    modelProvider.when(ModelProvider::getInstance).thenReturn(model);
  }

  @After
  public void release() {
    dalStatic.close();
    contextStatic.close();
    messages.close();
    targets.close();
    access.close();
    resolver.close();
    providerStatic.close();
    modelProvider.close();
  }

  // --- fixtures ----------------------------------------------------------------------------------

  private ETGOAttrDef definition(String id, String type, boolean active) {
    ETGOAttrDef definition = mock(ETGOAttrDef.class);
    when(definition.getId()).thenReturn(id);
    when(definition.getDataType()).thenReturn(type);
    when(definition.isActive()).thenReturn(active);
    when(definition.getSearchKey()).thenReturn("code_" + id);
    when(definition.getName()).thenReturn("name " + id);
    windowDefinitions.add(definition);
    if (active) {
      gridDefinitions.add(definition);
    }
    return definition;
  }

  /** The four types, active, defined on the window. */
  private void typedDefinitions() {
    definition(TEXT_DEF, "T", true);
    definition(NUMBER_DEF, "N", true);
    definition(DATE_DEF, "D", true);
    definition(LIST_DEF, "L", true);
  }

  private ETGOAttrRecordValue storedValue(ETGOAttrDef definition, String text, boolean active) {
    ETGOAttrRecordValue value = mock(ETGOAttrRecordValue.class);
    String valueId = "VALUE_" + definition.getId();
    when(value.getId()).thenReturn(valueId);
    when(value.getAttributeDefinition()).thenReturn(definition);
    when(value.get("attributeDefinition")).thenReturn(definition);
    when(value.get("textValue")).thenReturn(text);
    when(value.isActive()).thenReturn(active);
    storedValues.add(value);
    return value;
  }

  private static Map<String, String> params(String spec, String recordId) {
    Map<String, String> params = new HashMap<>();
    if (spec != null) {
      params.put("attrSpec", spec);
    }
    if (recordId != null) {
      params.put("attrRecord", recordId);
    }
    return params;
  }

  private static JSONObject write(Object values) throws Exception {
    return new JSONObject().put("attrSpec", "sales-order").put("recordId", RECORD_ID).put("values", values);
  }

  private static JSONObject error(NeoResponse response) throws Exception {
    return response.getBody().getJSONObject("error");
  }

  private static void assertError(NeoResponse response, int status, String code, String messageKey) throws Exception {
    assertNotNull(response);
    assertEquals(status, response.getHttpStatus());
    assertEquals(code, error(response).getString("code"));
    if (messageKey != null) {
      assertEquals(messageKey, error(response).getJSONArray("messageKeys").getString(0));
    }
  }

  private static JSONObject row(NeoResponse response) throws Exception {
    assertEquals(200, response.getHttpStatus());
    return response.getBody().getJSONObject("response").getJSONArray("data").getJSONObject(0);
  }

  private void assertNothingWritten() {
    verify(dal, never()).save(any());
    verify(dal, never()).remove(any());
    assertTrue(created.isEmpty());
  }

  // --- request detection -------------------------------------------------------------------------

  @Test
  public void aReadIsARecordReadWheneverAttrRecordIsPresentWhateverItsValue() {
    assertTrue(AttributeRecordValues.isRecordRead(params("sales-order", "")));
    assertTrue(AttributeRecordValues.isRecordRead(params(null, "x")));
    assertFalse(AttributeRecordValues.isRecordRead(params("sales-order", null)));
    assertFalse(AttributeRecordValues.isRecordRead(null));
  }

  @Test
  public void aCreateIsARecordWriteWheneverItsBodyHasValues() throws Exception {
    assertTrue(AttributeRecordValues.isRecordWrite(new JSONObject().put("values", JSONObject.NULL)));
    assertTrue(AttributeRecordValues.isRecordWrite(new JSONObject().put("values", "text")));
    assertFalse(AttributeRecordValues.isRecordWrite(new JSONObject().put("textValue", "x")));
    assertFalse(AttributeRecordValues.isRecordWrite(null));
  }

  // --- read: errors ------------------------------------------------------------------------------

  @Test
  public void aReadWithoutTheSpecOrTheRecordIsAnOrphanRequest() throws Exception {
    for (Map<String, String> orphan : List.of(params(null, RECORD_ID), params("sales-order", null),
        params("sales-order", " "), params(" ", RECORD_ID))) {
      assertError(AttributeRecordValues.read(orphan), 400, "custom_fields_orphan_parameter",
          "ETGO_CustomFieldsOrphanParameter");
    }
    resolver.verifyNoInteractions();
  }

  @Test
  public void aReadOnAWindowThatDoesNotAcceptCustomFieldsIsRefusedWith400() throws Exception {
    assertError(AttributeRecordValues.read(params("bank-statement", RECORD_ID)), 400,
        "custom_fields_window_not_allowed", "ETGO_CustomFieldsWindowNotAllowed");
    resolver.verifyNoInteractions();
  }

  @Test
  public void anAllowedWindowWithoutAnActiveSpecOrHeaderIsAlsoNotAllowed() throws Exception {
    targets.when(() -> CustomFieldTargets.header(spec)).thenReturn(null);

    assertError(AttributeRecordValues.read(params("sales-order", RECORD_ID)), 400,
        "custom_fields_window_not_allowed", null);

    targets.when(() -> CustomFieldTargets.spec("sales-order")).thenReturn(null);
    assertError(AttributeRecordValues.read(params("sales-order", RECORD_ID)), 400,
        "custom_fields_window_not_allowed", null);
  }

  @Test
  public void aReadWithoutAccessToTheWindowIsForbiddenAndNeverLooksTheRecordUp() throws Exception {
    windowAccess = false;

    assertError(AttributeRecordValues.read(params("sales-order", RECORD_ID)), 403, "forbidden", null);

    assertEquals(List.of("GET"), accessChecks);
    assertTrue(lookups.isEmpty());
  }

  @Test
  public void aSpecWithoutAWindowIsForbidden() throws Exception {
    when(spec.getADWindow()).thenReturn(null);

    assertError(AttributeRecordValues.read(params("sales-order", RECORD_ID)), 403, "forbidden", null);
  }

  @Test
  public void aMissingAnotherClientsAndAnUnreadableRecordAnswerTheSame404() throws Exception {
    filteredRecord = null;
    unfilteredRecord = null;

    NeoResponse missing = AttributeRecordValues.read(params("sales-order", "MISSING"));
    NeoResponse otherClient = AttributeRecordValues.read(params("sales-order", "OTHER_CLIENTS_ID"));
    NeoResponse unreadableOrg = AttributeRecordValues.read(params("sales-order", "OTHER_ORGS_ID"));

    assertEquals(404, missing.getHttpStatus());
    assertEquals(missing.getBody().toString(), otherClient.getBody().toString());
    assertEquals(missing.getBody().toString(), unreadableOrg.getBody().toString());
    assertEquals(AttributeRecordTarget.RECORD_NOT_FOUND, error(missing).getString("message"));
  }

  @Test
  public void everyLookupIsBoundToTheSessionsClientAndReadableOrganizations() {
    filteredRecord = null;
    unfilteredRecord = null;

    AttributeRecordValues.read(params("sales-order", "SOMEONE_ELSES"));

    assertEquals(2, lookups.size());
    for (Object[] lookup : lookups) {
      assertSame(table, lookup[0]);
      assertEquals("SOMEONE_ELSES", lookup[1]);
      assertEquals(OWN_CLIENT, lookup[2]);
      assertEquals(ORGS, lookup[3]);
    }
    assertEquals(FILTER, lookups.get(0)[4]);
    assertNull(lookups.get(1)[4]);
  }

  @Test
  public void aReadableRecordOfTheTableOutsideTheWindowIs422() throws Exception {
    filteredRecord = null;

    assertError(AttributeRecordValues.read(params("sales-order", RECORD_ID)), 422,
        "custom_field_record_outside_window", "ETGO_CustomFieldsRecordOutsideWindow");
  }

  @Test
  public void aWindowWithoutAHeaderFilterNeverAsksTwiceBeforeSayingNotFound() throws Exception {
    targets.when(() -> CustomFieldTargets.windowFilter(any(SFSpec.class))).thenReturn(" ");
    filteredRecord = null;
    unfilteredRecord = mock(BaseOBObject.class);

    assertEquals(404, AttributeRecordValues.read(params("sales-order", RECORD_ID)).getHttpStatus());
    assertEquals(1, lookups.size());
  }

  @Test
  public void pendingWritesAreFlushedBeforeTheRecordIsLookedUp() throws Exception {
    typedDefinitions();

    AttributeRecordValues.read(params("sales-order", RECORD_ID));

    assertTrue("a record created earlier in the same transaction must be visible", flushesAtLastLookup >= 1);
  }

  // --- read: body --------------------------------------------------------------------------------

  @Test
  public void aReadAnswersTheRecordWithItsActiveDefinitionsOptionsAndActiveValues() throws Exception {
    ETGOAttrDef text = definition(TEXT_DEF, "T", true);
    ETGOAttrDef list = definition(LIST_DEF, "L", true);
    definition("DEF_INACTIVE", "T", false);
    storedValue(text, "red", true);
    storedValue(list, "A", false);
    ETGOAttrDefOption option = mock(ETGOAttrDefOption.class);
    when(option.getAttributeDefinition()).thenReturn(list);
    when(option.getValue()).thenReturn("A");
    when(option.getName()).thenReturn("Alpha");
    options.add(option);

    JSONObject data = row(AttributeRecordValues.read(params("sales-order", RECORD_ID)));

    assertEquals(RECORD_ID, data.getString("id"));
    assertEquals("sales-order", data.getString("spec"));
    assertEquals("259", data.getString("tableId"));
    assertTrue(data.getBoolean("editable"));
    assertEquals(2, data.getJSONArray("definitions").length());
    JSONObject listJson = data.getJSONArray("definitions").getJSONObject(1);
    assertEquals(LIST_DEF, listJson.getString("id"));
    assertEquals("A", listJson.getJSONArray("options").getJSONObject(0).getString("value"));
    assertEquals("Alpha", listJson.getJSONArray("options").getJSONObject(0).getString("label"));
    JSONObject attributes = data.getJSONObject("_attributes");
    assertEquals("red", attributes.getJSONObject(TEXT_DEF).getString("value"));
    assertEquals("VALUE_" + TEXT_DEF, attributes.getJSONObject(TEXT_DEF).getString("id"));
    assertFalse("a deactivated value is not read", attributes.has(LIST_DEF));
  }

  @Test
  public void aRecordWithoutDefinitionsOrValuesAnswersEmptyCollections() throws Exception {
    JSONObject data = row(AttributeRecordValues.read(params("sales-order", RECORD_ID)));

    assertEquals(0, data.getJSONArray("definitions").length());
    assertEquals(0, data.getJSONObject("_attributes").length());
    verify(valueQuery, never()).list();
  }

  @Test
  public void editableIsDecidedByTheLockRuleOfTheRecordsWindow() throws Exception {
    targets.when(() -> CustomFieldTargets.lock("sales-order")).thenReturn(CustomFieldLock.PROCESSED);

    row(AttributeRecordValues.read(params("sales-order", RECORD_ID)));

    resolver.verify(() -> AttributeTargetResolver.isEditable(targetRecord, CustomFieldLock.PROCESSED));
  }

  @Test
  public void aRecordOutOfDraftIsStillReadAndSaysItIsNotEditable() throws Exception {
    editable = false;

    assertFalse(row(AttributeRecordValues.read(params("sales-order", RECORD_ID))).getBoolean("editable"));
  }

  // --- write: malformed --------------------------------------------------------------------------

  @Test
  public void aMalformedWriteIsAnInvalidRequestAndTouchesNothing() throws Exception {
    List<JSONObject> malformed = List.of(
        new JSONObject().put("recordId", RECORD_ID).put("values", new JSONObject()),
        new JSONObject().put("attrSpec", "sales-order").put("values", new JSONObject()),
        new JSONObject().put("attrSpec", "sales-order").put("recordId", RECORD_ID),
        new JSONObject().put("attrSpec", " ").put("recordId", RECORD_ID).put("values", new JSONObject()),
        new JSONObject().put("attrSpec", "sales-order").put("recordId", "").put("values", new JSONObject()),
        write("a string"), write(JSONObject.NULL), write(new org.codehaus.jettison.json.JSONArray()));

    for (JSONObject body : malformed) {
      assertError(AttributeRecordValues.write(body), 400, "custom_fields_invalid_request",
          "ETGO_CustomFieldsInvalidRecordRequest");
    }
    resolver.verifyNoInteractions();
    assertNothingWritten();
  }

  @Test
  public void invalidRecordWriteIsTheSameRefusalTheHandlerGivesAForeignMethod() throws Exception {
    assertError(AttributeRecordValues.invalidRecordWrite(), 400, "custom_fields_invalid_request",
        "ETGO_CustomFieldsInvalidRecordRequest");
  }

  // --- write: window, access, record -------------------------------------------------------------

  @Test
  public void aWriteOnAWindowThatDoesNotAcceptCustomFieldsIs422() throws Exception {
    JSONObject body = write(new JSONObject()).put("attrSpec", "bank-statement");

    assertError(AttributeRecordValues.write(body), 422, "custom_fields_window_not_allowed",
        "ETGO_CustomFieldsWindowNotAllowed");
  }

  @Test
  public void aWriteNeedsWriteAccessToTheWindow() throws Exception {
    windowAccess = false;

    assertError(AttributeRecordValues.write(write(new JSONObject())), 403, "forbidden", null);

    assertEquals(List.of("PUT"), accessChecks);
    assertNothingWritten();
  }

  /** A role that can only read the window reads its record's custom fields but cannot write them. */
  @Test
  public void readAccessAloneIsRefusedOnWrite() throws Exception {
    access.when(() -> NeoAccessHelper.hasWindowAccess(anyString(), anyString()))
        .thenAnswer(i -> "GET".equals(i.getArgument(1)));

    row(AttributeRecordValues.read(params("sales-order", RECORD_ID)));
    assertError(AttributeRecordValues.write(write(new JSONObject())), 403, "forbidden", null);

    assertNothingWritten();
  }

  @Test
  public void aWriteOnAMissingOrForeignRecordIsTheSame404AsARead() throws Exception {
    filteredRecord = null;
    unfilteredRecord = null;
    typedDefinitions();

    NeoResponse written = AttributeRecordValues.write(write(new JSONObject().put(TEXT_DEF, "x")));
    NeoResponse read = AttributeRecordValues.read(params("sales-order", RECORD_ID));

    assertEquals(404, written.getHttpStatus());
    assertEquals(read.getBody().toString(), written.getBody().toString());
    assertNothingWritten();
  }

  @Test
  public void aWriteOnARecordOutsideTheWindowIs422() throws Exception {
    filteredRecord = null;

    assertError(AttributeRecordValues.write(write(new JSONObject())), 422, "custom_field_record_outside_window", null);
    assertNothingWritten();
  }

  @Test
  public void aRecordOutOfDraftIsNotEditableAndNothingIsWritten() throws Exception {
    typedDefinitions();
    editable = false;

    NeoResponse response = AttributeRecordValues.write(write(new JSONObject().put(TEXT_DEF, "x")));

    assertError(response, 422, "business_rule", "ETGO_CustomFieldRecordNotEditable");
    assertNothingWritten();
  }

  @Test
  public void aProcessedRecordOfAWindowWithoutDraftIsRefusedWithTheProcessedKey() throws Exception {
    typedDefinitions();
    editable = false;
    targets.when(() -> CustomFieldTargets.lock("sales-order")).thenReturn(CustomFieldLock.PROCESSED);

    NeoResponse response = AttributeRecordValues.write(write(new JSONObject().put(TEXT_DEF, "x")));

    assertError(response, 422, "business_rule", "ETGO_CustomFieldRecordProcessed");
    assertNothingWritten();
  }

  @Test
  public void theDraftCheckComesBeforeTheKeysAreJudged() throws Exception {
    editable = false;

    assertError(AttributeRecordValues.write(write(new JSONObject().put("NOT_A_FIELD", "x"))), 422, "business_rule",
        "ETGO_CustomFieldRecordNotEditable");
  }

  @Test
  public void aWriteFlushesPendingWritesBeforeLookingTheRecordUp() throws Exception {
    typedDefinitions();

    AttributeRecordValues.write(write(new JSONObject().put(TEXT_DEF, "x")));

    assertTrue(flushesAtLastLookup >= 1);
  }

  // --- write: keys and values --------------------------------------------------------------------

  @Test
  public void anUnknownKeyIs422AndNamesTheKey() throws Exception {
    typedDefinitions();

    NeoResponse response = AttributeRecordValues.write(write(new JSONObject().put("NOT_A_FIELD", "x")));

    assertError(response, 422, "custom_field_unknown", "ETGO_CustomFieldUnknown");
    assertEquals("NOT_A_FIELD", error(response).getString("field"));
    assertNothingWritten();
  }

  @Test
  public void aDefinitionOfAnotherClientOrWindowIsUnknownBecauseDefinitionsAreResolvedInTheSessionsScope()
      throws Exception {
    typedDefinitions(); // the scoped query does not return the foreign definition "FOREIGN_DEF"

    NeoResponse response = AttributeRecordValues.write(write(new JSONObject().put("FOREIGN_DEF", "x")));

    assertError(response, 422, "custom_field_unknown", "ETGO_CustomFieldUnknown");
    assertEquals("FOREIGN_DEF", error(response).getString("field"));
    verify(windowQuery).setParameter("spec", SPEC_ID);
    verify(windowQuery).setParameter("client", OWN_CLIENT);
    verify(windowQuery).setParameterList("orgs", ORGS);
  }

  @Test
  public void anInactiveDefinitionIsRefusedNamingTheKey() throws Exception {
    definition("DEF_OFF", "T", false);

    NeoResponse response = AttributeRecordValues.write(write(new JSONObject().put("DEF_OFF", "x")));

    assertError(response, 422, "business_rule", "ETGO_CustomFieldDefinitionInactive");
    assertEquals("DEF_OFF", error(response).getString("field"));
    assertNothingWritten();
  }

  @Test
  public void anInvalidInputIsRefusedWithTheCodeOfItsTypeAndNamesTheKey() throws Exception {
    typedDefinitions();
    Object[][] cases = {
        { TEXT_DEF, 5, "business_rule", "ETGO_CustomFieldValueTypeMismatch" },
        { TEXT_DEF, " ", "business_rule", "ETGO_CustomFieldValueEmpty" },
        { LIST_DEF, true, "business_rule", "ETGO_CustomFieldValueTypeMismatch" },
        { LIST_DEF, "", "business_rule", "ETGO_CustomFieldValueEmpty" },
        { NUMBER_DEF, "abc", "invalid_value", "ETGO_CustomFieldInvalidNumber" },
        { DATE_DEF, "2026-13-45", "invalid_value", "ETGO_CustomFieldInvalidDate" },
        { DATE_DEF, "2026-02-30", "invalid_value", "ETGO_CustomFieldInvalidDate" } };

    for (Object[] c : cases) {
      NeoResponse response = AttributeRecordValues.write(write(new JSONObject().put((String) c[0], c[1])));

      assertError(response, 422, (String) c[2], (String) c[3]);
      assertEquals(c[0], error(response).getString("field"));
    }
    assertNothingWritten();
  }

  /**
   * ETP-6747: a text longer than the value column reached the DAL, whose length check answered a raw 500
   * ("ETGO_Attr_Record_Value.textValue: Value too long"). It is refused first, naming the field and the limit.
   */
  @Test
  public void aTextOrListLongerThanTheValueColumnIsInvalidValueNamingTheField() throws Exception {
    typedDefinitions();
    String tooLong = "x".repeat(TEXT_COLUMN_LENGTH + 1);

    for (String key : new String[] { TEXT_DEF, LIST_DEF }) {
      NeoResponse response = AttributeRecordValues.write(write(new JSONObject().put(key, tooLong)));

      assertError(response, 422, "invalid_value", ConfigurableAttributeRules.MSG_VALUE_TOO_LONG);
      assertEquals(key, error(response).getString("field"));
      messages.verify(() -> NeoMessageText.text(ConfigurableAttributeRules.MSG_VALUE_TOO_LONG,
          new Object[] { "name " + key, TEXT_COLUMN_LENGTH }));
    }
    assertNothingWritten();
  }

  @Test
  public void aTextOfExactlyTheColumnLengthIsWritten() throws Exception {
    typedDefinitions();
    String longest = "x".repeat(TEXT_COLUMN_LENGTH);

    NeoResponse response = AttributeRecordValues.write(write(new JSONObject().put(TEXT_DEF, longest)));

    assertEquals(200, response.getHttpStatus());
    verify(created.get(0)).setTextValue(longest);
  }

  @Test
  public void aSingleBadValueWritesNothingAtAll() throws Exception {
    typedDefinitions();
    storedValue(windowDefinitions.get(0), "old", true);
    JSONObject values = new JSONObject().put(TEXT_DEF, "new").put(NUMBER_DEF, "abc").put(DATE_DEF, "2026-12-04")
        .put(LIST_DEF, JSONObject.NULL);

    NeoResponse response = AttributeRecordValues.write(write(values));

    assertError(response, 422, "invalid_value", "ETGO_CustomFieldInvalidNumber");
    assertNothingWritten();
    verify(storedValues.get(0), never()).setTextValue(any());
  }

  // --- write: merge ------------------------------------------------------------------------------

  @Test
  public void aNewValueIsCreatedForTheRecordInItsClientAndOrganization() throws Exception {
    ETGOAttrDef text = definition(TEXT_DEF, "T", true);

    NeoResponse response = AttributeRecordValues.write(write(new JSONObject().put(TEXT_DEF, "red")));

    assertEquals(200, response.getHttpStatus());
    assertEquals(1, created.size());
    ETGOAttrRecordValue value = created.get(0);
    verify(value).setClient(recordClient);
    verify(value).setOrganization(recordOrg);
    verify(value).setAttributeDefinition(text);
    verify(value).setRecordId(RECORD_ID);
    verify(value).setTextValue("red");
    verify(value).setNumberValue(null);
    verify(value).setDateValue(null);
    verify(value).setActive(true);
    verify(dal).save(value);
  }

  @Test
  public void anExistingValueIsReplacedAndReactivatedWithOnlyTheTypedColumnSet() throws Exception {
    ETGOAttrDef number = definition(NUMBER_DEF, "N", true);
    ETGOAttrRecordValue existing = storedValue(number, null, false);

    AttributeRecordValues.write(write(new JSONObject().put(NUMBER_DEF, "12.50")));

    assertTrue("no second row for the same definition", created.isEmpty());
    verify(existing).setNumberValue(new BigDecimal("12.50"));
    verify(existing).setTextValue(null);
    verify(existing).setDateValue(null);
    verify(existing).setActive(true);
    verify(dal).save(existing);
  }

  @Test
  public void everyTypeIsStoredInItsOwnColumn() throws Exception {
    typedDefinitions();
    definition("DEF_OPT", "L", true);
    JSONObject values = new JSONObject().put(TEXT_DEF, "red").put(NUMBER_DEF, 3).put(DATE_DEF, "2026-12-04T10:30:00")
        .put("DEF_OPT", "A");

    AttributeRecordValues.write(write(values));

    assertEquals(4, created.size());
    Map<String, ETGOAttrRecordValue> byDefinition = new HashMap<>();
    for (ETGOAttrRecordValue value : created) {
      ArgumentCaptor<ETGOAttrDef> captor = ArgumentCaptor.forClass(ETGOAttrDef.class);
      verify(value).setAttributeDefinition(captor.capture());
      byDefinition.put(captor.getValue().getId(), value);
    }
    verify(byDefinition.get(TEXT_DEF)).setTextValue("red");
    verify(byDefinition.get(NUMBER_DEF)).setNumberValue(new BigDecimal("3"));
    Date day = Date.from(LocalDate.of(2026, 12, 4).atStartOfDay(ZoneId.systemDefault()).toInstant());
    verify(byDefinition.get(DATE_DEF)).setDateValue(day);
    verify(byDefinition.get("DEF_OPT")).setTextValue("A");
  }

  @Test
  public void aNullDeletesTheStoredValueAndFlushesIt() throws Exception {
    ETGOAttrDef text = definition(TEXT_DEF, "T", true);
    ETGOAttrRecordValue existing = storedValue(text, "red", true);

    NeoResponse response = AttributeRecordValues.write(write(new JSONObject().put(TEXT_DEF, JSONObject.NULL)));

    assertEquals(200, response.getHttpStatus());
    verify(dal).remove(existing);
    verify(dal, never()).save(any());
    assertTrue(created.isEmpty());
    assertTrue("the delete is flushed on its own", flushes >= 2);
  }

  @Test
  public void aNullForAFieldWithoutAValueDoesNothing() throws Exception {
    definition(TEXT_DEF, "T", true);

    assertEquals(200, AttributeRecordValues.write(write(new JSONObject().put(TEXT_DEF, JSONObject.NULL)))
        .getHttpStatus());

    assertNothingWritten();
  }

  @Test
  public void aKeyThatIsNotSentIsLeftAlone() throws Exception {
    ETGOAttrDef text = definition(TEXT_DEF, "T", true);
    ETGOAttrDef number = definition(NUMBER_DEF, "N", true);
    ETGOAttrRecordValue untouched = storedValue(number, null, true);
    ETGOAttrRecordValue sent = storedValue(text, "old", true);

    AttributeRecordValues.write(write(new JSONObject().put(TEXT_DEF, "new")));

    verify(sent).setTextValue("new");
    verify(untouched, never()).setTextValue(any());
    verify(untouched, never()).setNumberValue(any());
    verify(dal, never()).remove(untouched);
    verify(dal, never()).save(untouched);
    ArgumentCaptor<List<String>> requested = ArgumentCaptor.forClass(List.class);
    verify(valueQuery, atLeastOnce()).setParameterList(eq("definitions"), requested.capture());
    assertEquals(List.of(TEXT_DEF), requested.getAllValues().get(0));
  }

  @Test
  public void aWriteOfNothingIsASuccessThatReadsTheRecord() throws Exception {
    typedDefinitions();

    JSONObject data = row(AttributeRecordValues.write(write(new JSONObject())));

    assertEquals(RECORD_ID, data.getString("id"));
    assertEquals(4, data.getJSONArray("definitions").length());
    assertNothingWritten();
    verify(valueQuery, times(1)).list(); // only the answer's read: no existing values were looked up
  }

  @Test
  public void aWriteAnswersTheSameBodyAsARead() throws Exception {
    ETGOAttrDef text = definition(TEXT_DEF, "T", true);
    storedValue(text, "red", true);

    NeoResponse written = AttributeRecordValues.write(write(new JSONObject().put(TEXT_DEF, "red")));
    NeoResponse read = AttributeRecordValues.read(params("sales-order", RECORD_ID));

    assertEquals(read.getBody().toString(), written.getBody().toString());
  }

  // --- write: the event handler's refusals -------------------------------------------------------

  @Test
  public void aRefusalOfTheValueEventHandlerNamesItsKeyAndRollsTheRequestBack() throws Exception {
    definition(LIST_DEF, "L", true);
    failFlushAfterSave = MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_ENUM_VALUE_NOT_OPTION);

    NeoResponse response = AttributeRecordValues.write(write(new JSONObject().put(LIST_DEF, "NOT_AN_OPTION")));

    assertError(response, 422, "business_rule", ConfigurableAttributeRules.MSG_ENUM_VALUE_NOT_OPTION);
    assertEquals(LIST_DEF, error(response).getString("field"));
    verify(dal).rollbackAndClose();
  }

  @Test
  public void aWriteThatSucceedsNeverRollsBack() throws Exception {
    definition(TEXT_DEF, "T", true);

    AttributeRecordValues.write(write(new JSONObject().put(TEXT_DEF, "red")));

    verify(dal, never()).rollbackAndClose();
  }

  @Test
  public void aRefusalOnTheSecondValueStopsAtItAndRollsEverythingBack() throws Exception {
    definition(TEXT_DEF, "T", true);
    definition(LIST_DEF, "L", true);
    List<String> saves = new ArrayList<>();
    doAnswer(i -> {
      saves.add("save");
      saved = true;
      failFlushAfterSave = saves.size() == 2
          ? MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_ENUM_VALUE_NOT_OPTION) : null;
      return null;
    }).when(dal).save(any());

    NeoResponse response = AttributeRecordValues.write(
        write(new JSONObject().put(TEXT_DEF, "red").put(LIST_DEF, "bad")));

    assertEquals(422, response.getHttpStatus());
    assertTrue(new HashSet<>(Arrays.asList(TEXT_DEF, LIST_DEF)).contains(error(response).getString("field")));
    verify(dal).rollbackAndClose();
    assertEquals(Collections.nCopies(2, "save"), saves);
  }

  // --- write: mandatory fields (ETP-6693) --------------------------------------------------------

  private ETGOAttrDef mandatory(String id, String type, boolean active) {
    ETGOAttrDef definition = definition(id, type, active);
    when(definition.isMandatory()).thenReturn(true);
    return definition;
  }

  @Test
  public void aNullOnAMandatoryFieldIsRefusedNamingItAndNothingIsDeleted() throws Exception {
    ETGOAttrDef text = mandatory(TEXT_DEF, "T", true);
    storedValue(text, "red", true);

    NeoResponse response = AttributeRecordValues.write(write(new JSONObject().put(TEXT_DEF, JSONObject.NULL)));

    assertError(response, 422, "business_rule", ConfigurableAttributeRules.MSG_MANDATORY);
    assertEquals(TEXT_DEF, error(response).getString("field"));
    assertNothingWritten();
    // The name fills {0}: a lone String argument would bind to text(key, language, args) and be read as a language.
    messages.verify(() -> NeoMessageText.text(ConfigurableAttributeRules.MSG_MANDATORY, (Object) ("name " + TEXT_DEF)));
  }

  @Test
  public void aWriteThatLeavesAMandatoryFieldWithoutAValueIsRefusedNamingIt() throws Exception {
    definition(TEXT_DEF, "T", true);
    mandatory(NUMBER_DEF, "N", true);

    NeoResponse response = AttributeRecordValues.write(write(new JSONObject().put(TEXT_DEF, "red")));

    assertError(response, 422, "business_rule", ConfigurableAttributeRules.MSG_MANDATORY);
    assertEquals(NUMBER_DEF, error(response).getString("field"));
    assertNothingWritten();
    messages.verify(() -> NeoMessageText.text(ConfigurableAttributeRules.MSG_MANDATORY, (Object) ("name " + NUMBER_DEF)));
  }

  @Test
  public void aMandatoryFieldIsSatisfiedByItsStoredValueOrByTheWriteItself() throws Exception {
    definition(TEXT_DEF, "T", true);
    ETGOAttrDef number = mandatory(NUMBER_DEF, "N", true);
    mandatory(DATE_DEF, "D", true);
    storedValue(number, null, true);

    NeoResponse response = AttributeRecordValues.write(
        write(new JSONObject().put(TEXT_DEF, "red").put(DATE_DEF, "2026-12-11")));

    assertEquals(200, response.getHttpStatus());
  }

  @Test
  public void anInactiveValueDoesNotSatisfyAMandatoryFieldButAnInactiveDefinitionIsNotRequired() throws Exception {
    definition(TEXT_DEF, "T", true);
    ETGOAttrDef number = mandatory(NUMBER_DEF, "N", true);
    storedValue(number, null, false);
    mandatory("DEF_OFF", "T", false);

    NeoResponse refused = AttributeRecordValues.write(write(new JSONObject().put(TEXT_DEF, "red")));

    assertEquals(NUMBER_DEF, error(refused).getString("field"));
    NeoResponse accepted = AttributeRecordValues.write(
        write(new JSONObject().put(TEXT_DEF, "red").put(NUMBER_DEF, 1)));
    assertEquals(200, accepted.getHttpStatus());
  }
}
