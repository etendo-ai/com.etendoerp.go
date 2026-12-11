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
 * All portions are Copyright © 2021–2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.MockedStatic;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.ui.Tab;
import org.openbravo.model.common.enterprise.DocumentType;

import com.etendoerp.go.schemaforge.util.AccountingDimensionActivation;
import com.etendoerp.go.schemaforge.util.NeoAdminMode;

/**
 * Unit tests for {@link InactiveDimensionFence}: a sales document accepts no value for a project
 * or cost center the accounting schema has deactivated, and the schema leaves them out.
 *
 * <p>Repro of QA CP-11: a sales order created through MCP with a {@code project} stored it
 * although the window hides the field. The activation decision itself is
 * {@code AccountingDimensionActivationTest}'s; here it is a stubbed answer.</p>
 *
 * @covers com.etendoerp.go.schemaforge.InactiveDimensionFence
 */
class InactiveDimensionFenceTest {

  private static final String TABLE_ID = "TABLE-1";
  private static final String ENTITY = "TestDocument";
  private static final String RECORD_ID = "REC-1";
  private static final Set<String> SOO = Set.of("SOO");

  private MockedStatic<AccountingDimensionActivation> activation;
  private MockedStatic<ModelProvider> modelProvider;
  private MockedStatic<OBDal> dalStatic;
  private MockedStatic<OBContext> contextStatic;
  private MockedStatic<NeoAdminMode> adminMode;
  private OBDal dal;

  @BeforeEach
  void setUp() {
    activation = mockStatic(AccountingDimensionActivation.class);
    modelProvider = mockStatic(ModelProvider.class);
    dalStatic = mockStatic(OBDal.class);
    contextStatic = mockStatic(OBContext.class);
    adminMode = mockStatic(NeoAdminMode.class);

    Entity entity = mock(Entity.class);
    when(entity.getName()).thenReturn(ENTITY);
    ModelProvider provider = mock(ModelProvider.class);
    when(provider.getEntityByTableId(TABLE_ID)).thenReturn(entity);
    modelProvider.when(ModelProvider::getInstance).thenReturn(provider);
    dal = mock(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);
  }

  @AfterEach
  void tearDown() {
    adminMode.close();
    contextStatic.close();
    dalStatic.close();
    modelProvider.close();
    activation.close();
  }

  // ---------------------------------------------------------------------------
  // fixtures
  // ---------------------------------------------------------------------------

  /** The element types the stubbed activation answer reports inactive, for any request. */
  private void inactive(String... elementTypes) {
    Set<String> answer = Set.of(elementTypes);
    activation.when(() -> AccountingDimensionActivation.inactiveElements(anyCollection(),
        eq(TABLE_ID), any())).thenReturn(answer);
  }

  private static BaseOBObject ref(String id) {
    BaseOBObject ref = mock(BaseOBObject.class);
    when(ref.getId()).thenReturn(id);
    return ref;
  }

  /** A stored record whose project is {@code PRJ-1} and cost center {@code CC-1}. */
  private BaseOBObject stored() {
    BaseOBObject storedRecord = mock(BaseOBObject.class);
    Entity entity = mock(Entity.class);
    when(storedRecord.getEntity()).thenReturn(entity);
    BaseOBObject project = ref("PRJ-1");
    BaseOBObject costcenter = ref("CC-1");
    when(storedRecord.get("project")).thenReturn(project);
    when(storedRecord.get("costcenter")).thenReturn(costcenter);
    when(dal.get(ENTITY, RECORD_ID)).thenReturn(storedRecord);
    return storedRecord;
  }

  private static NeoContext context(String method, String recordId, JSONObject body) {
    Table table = mock(Table.class);
    when(table.getId()).thenReturn(TABLE_ID);
    Tab tab = mock(Tab.class);
    when(tab.getTable()).thenReturn(table);
    return NeoContext.builder().specName("sales-order").entityName("header").httpMethod(method)
        .recordId(recordId).endpointType(NeoEndpointType.CRUD).requestBody(body).adTab(tab)
        .build();
  }

  private static JSONObject body(String key, Object value) throws Exception {
    return new JSONObject().put(key, value);
  }

  // ---------------------------------------------------------------------------
  // the 422
  // ---------------------------------------------------------------------------

  @Test
  @DisplayName("a create that sets an inactive dimension answers the 422 contract")
  void createWithAnInactiveDimensionAnswersTheContract() throws Exception {
    inactive("PJ");

    NeoResponse response = InactiveDimensionFence.checkWrite(
        context("POST", null, body("project", "PRJ-9")), SOO, null);

    assertNotNull(response);
    assertEquals(422, response.getHttpStatus());
    JSONObject error = response.getBody().getJSONObject("error");
    assertEquals("accounting_dimension_inactive", error.getString("code"));
    assertEquals("[\"project\"]", error.getJSONArray("fields").toString());
    assertEquals("ETGO_AccountingDimensionInactive",
        error.getJSONArray("messageKeys").getString(0));
    assertEquals("[\"project\"]",
        error.getJSONObject("messageParams").getJSONArray("fields").toString());
    assertTrue(error.getString("message").startsWith("project cannot be set"));
    activation.verify(() -> AccountingDimensionActivation.inactiveElements(
        List.of("PJ"), TABLE_ID, SOO));
  }

  /** Rows: case, method, body key, body value, whether it is refused (a record is stored). */
  static Stream<Arguments> writes() throws Exception {
    return Stream.of(
        Arguments.of("PUT of a different project", "PUT", "project", new JSONObject().put("id", "PRJ-2"),
            true),
        Arguments.of("PATCH of a different project", "PATCH", "project", "PRJ-2", true),
        Arguments.of("PUT of a different cost center", "PUT", "costcenter",
            "CC-2", true),
        Arguments.of("PUT of the stored project as text", "PUT", "project", "PRJ-1", false),
        Arguments.of("PUT of the stored project as an object", "PUT", "project",
            new JSONObject().put("id", "PRJ-1"), false),
        Arguments.of("PUT clearing with null", "PUT", "project", JSONObject.NULL, false),
        Arguments.of("PUT clearing with blank text", "PUT", "project", "  ", false),
        Arguments.of("PUT clearing with an empty reference", "PUT", "project",
            new JSONObject().put("id", ""), false));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("writes")
  @DisplayName("only a non-blank value that differs from the stored one is refused")
  void onlyANewValueIsRefused(String scenario, String method, String key, Object value,
      boolean refused) throws Exception {
    stored();
    inactive("PJ", "CC");

    NeoResponse response = InactiveDimensionFence.checkWrite(
        context(method, RECORD_ID, body(key, value)), SOO, null);

    assertEquals(refused, response != null, scenario);
    if (refused) {
      assertEquals(422, response.getHttpStatus(), scenario);
    }
  }

  @Test
  @DisplayName("a body with both dimensions names only the inactive one")
  void onlyTheInactiveDimensionIsNamed() throws Exception {
    inactive("CC");
    JSONObject both = new JSONObject().put("project", "PRJ-9").put("costcenter", "CC-9");

    NeoResponse response = InactiveDimensionFence.checkWrite(context("POST", null, both), SOO, null);

    JSONArray fields = response.getBody().getJSONObject("error").getJSONArray("fields");
    assertEquals("[\"costcenter\"]", fields.toString());
  }

  @Test
  @DisplayName("an active dimension is not refused, so the existing document fences decide")
  void anActiveDimensionPasses() throws Exception {
    inactive();

    assertNull(InactiveDimensionFence.checkWrite(
        context("POST", null, body("project", "PRJ-9")), SOO, null));
  }

  /** Rows: case, request. None of them is a write the fence looks at. */
  static Stream<Arguments> notWrites() throws Exception {
    return Stream.of(
        Arguments.of("a GET", "GET", RECORD_ID, new JSONObject().put("project", "PRJ-9")),
        Arguments.of("a PUT without a record", "PUT", null, new JSONObject().put("project", "PRJ-9")),
        Arguments.of("a POST without a body", "POST", null, null),
        Arguments.of("a body that sets no dimension", "POST", null,
            new JSONObject().put("description", "x")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("notWrites")
  @DisplayName("requests that store no dimension value never reach the activation decision")
  void nonWritesAreNotJudged(String scenario, String method, String recordId, JSONObject body) {
    inactive("PJ", "CC");

    assertNull(InactiveDimensionFence.checkWrite(context(method, recordId, body), SOO, null),
        scenario);
    activation.verify(() -> AccountingDimensionActivation.inactiveElements(anyCollection(),
        any(), any()), never());
  }

  @Test
  @DisplayName("a failure while reading the configuration lets the write through")
  void failsOpenWhenTheActivationCannotBeRead() throws Exception {
    activation.when(() -> AccountingDimensionActivation.inactiveElements(anyCollection(),
        eq(TABLE_ID), any())).thenThrow(new IllegalStateException("no ledger"));

    assertNull(InactiveDimensionFence.checkWrite(
        context("POST", null, body("project", "PRJ-9")), SOO, null));
  }

  // ---------------------------------------------------------------------------
  // lines: the document type of the parent decides which configuration applies
  // ---------------------------------------------------------------------------

  @Test
  @DisplayName("a line is judged against the base type of its stored parent, not the handler's set")
  void aLineIsJudgedByItsParentsDocumentType() throws Exception {
    BaseOBObject line = stored();
    BaseOBObject parent = mock(BaseOBObject.class);
    Entity parentEntity = mock(Entity.class);
    when(parentEntity.hasProperty("transactionDocument")).thenReturn(true);
    when(parent.getEntity()).thenReturn(parentEntity);
    DocumentType type = mock(DocumentType.class);
    when(type.getDocumentCategory()).thenReturn("ARC");
    when(parent.get("transactionDocument")).thenReturn(type);
    when(line.get("invoice")).thenReturn(parent);
    inactive("PJ");

    NeoResponse response = InactiveDimensionFence.checkWrite(
        context("PUT", RECORD_ID, body("project", "PRJ-2")),
        InactiveDimensionFence.SALES_INVOICE_DOC_BASE_TYPES, "invoice");

    assertNotNull(response);
    activation.verify(() -> AccountingDimensionActivation.inactiveElements(
        List.of("PJ"), TABLE_ID, List.of("ARC")));
  }

  @Test
  @DisplayName("a line created without a known parent falls back to the handler's base types")
  void aLineWithoutAParentFallsBackToTheHandlersBaseTypes() throws Exception {
    inactive("PJ");

    NeoResponse response = InactiveDimensionFence.checkWrite(
        context("POST", null, body("project", "PRJ-9")), SOO, "salesOrder");

    assertNotNull(response);
    activation.verify(() -> AccountingDimensionActivation.inactiveElements(anyCollection(),
        any(), eq(SOO)));
  }

  // ---------------------------------------------------------------------------
  // helpers of the fence
  // ---------------------------------------------------------------------------

  /** Rows: value, whether the write path reads it as blank. */
  static Stream<Arguments> blanks() throws Exception {
    return Stream.of(
        Arguments.of("Java null", null, true),
        Arguments.of("JSON null", JSONObject.NULL, true),
        Arguments.of("empty text", "", true),
        Arguments.of("whitespace text", "  ", true),
        Arguments.of("object without an id", new JSONObject(), true),
        Arguments.of("object with a null id", new JSONObject().put("id", JSONObject.NULL), true),
        Arguments.of("object with an empty id", new JSONObject().put("id", ""), true),
        Arguments.of("text id", "PRJ-1", false),
        Arguments.of("object with an id", new JSONObject().put("id", "PRJ-1"), false));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("blanks")
  void isBlankReadsTheValueAsTheWritePathDoes(String scenario, Object sent, boolean blank) {
    assertEquals(blank, InactiveDimensionFence.isBlank(sent), scenario);
  }

  @Test
  @DisplayName("fieldsSetToAValue lists the dimensions that would store a new value, in display order")
  void fieldsSetToAValueListsTheChangingDimensions() throws Exception {
    BaseOBObject storedRecord = stored();
    JSONObject values = new JSONObject().put("costcenter", "CC-2").put("project", "PRJ-2");

    assertEquals(List.of("project", "costcenter"),
        InactiveDimensionFence.fieldsSetToAValue(storedRecord, values));
    assertEquals(List.of("project"), InactiveDimensionFence.fieldsSetToAValue(null,
        new JSONObject().put("project", "PRJ-2").put("costcenter", "")));
    assertTrue(InactiveDimensionFence.fieldsSetToAValue(storedRecord,
        new JSONObject().put("project", "PRJ-1").put("costcenter", "CC-1")).isEmpty());
  }

  // ---------------------------------------------------------------------------
  // schema
  // ---------------------------------------------------------------------------

  @Test
  @DisplayName("withheldFields names the properties of the inactive dimensions only")
  void withheldFieldsNamesTheInactiveProperties() {
    Entity entity = mock(Entity.class);
    when(entity.getTableId()).thenReturn(TABLE_ID);
    ModelProvider provider = mock(ModelProvider.class);
    when(provider.getEntity(ENTITY)).thenReturn(entity);
    modelProvider.when(ModelProvider::getInstance).thenReturn(provider);
    inactive("CC");

    Set<String> withheld = InactiveDimensionFence.withheldFields(ENTITY, SOO);

    assertEquals(Set.of("costcenter"), withheld);
    activation.verify(() -> AccountingDimensionActivation.inactiveElements(
        argThat(elements -> List.of("PJ", "CC").equals(List.copyOf(elements))), eq(TABLE_ID),
        eq(SOO)));
  }

  @Test
  @DisplayName("withheldFields withholds nothing when the configuration cannot be read")
  void withheldFieldsFailsOpen() {
    ModelProvider provider = mock(ModelProvider.class);
    when(provider.getEntity(ENTITY)).thenThrow(new IllegalStateException("model not ready"));
    modelProvider.when(ModelProvider::getInstance).thenReturn(provider);

    assertTrue(InactiveDimensionFence.withheldFields(ENTITY, SOO).isEmpty());
  }
}
