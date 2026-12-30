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

package com.etendoerp.go.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.Property;
import org.openbravo.model.ad.datamodel.Column;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.ui.Tab;

import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.selector.policy.NeoSelectorPolicy;

/**
 * Unit tests for {@code McpWriteRequestSupport#rejectClearedMandatoryFields}: an
 * {@code etendo_update} must not empty a field AD declares mandatory.
 *
 * <p>The rule is structural — AD mandatory flag plus the key the caller sent — so every table,
 * column and property below is a mock name; nothing here names an entity. The second half pins the
 * wiring: the check runs on the MCP update path only, after the type coercion and before the
 * entity pre-hook, and the REST CRUD and batch services never call it.
 *
 * <p>ETP-6988: it also covers the caller-required fields AD leaves optional
 * ({@code MCP_CONFIG.fields.userRequired}), on create, batch and update.
 *
 * @covers com.etendoerp.go.mcp.McpWriteRequestSupport
 * @covers com.etendoerp.go.mcp.McpCallerRequiredFields
 * @covers com.etendoerp.go.mcp.McpToolRouter
 * @covers com.etendoerp.go.mcp.McpRefusalOptions
 */
@DisplayName("etendo_update rejects clearing a required field")
class McpWriteRequestSupportClearedMandatoryTest {

  private static final String TABLE = "Mock_Doc";
  private static final String LANG = "es_ES";

  private MockedStatic<NeoSelectorPolicy> policyStatic;
  private MockedStatic<McpSchemaFieldBuilder> labelsStatic;
  private MockedStatic<McpQuerySupport> queryStatic;
  private Set<String> callerRequired;
  private Map<String, String[]> labels;
  private Set<String> serverResolved;
  private Tab adTab;
  private Entity entity;
  private final List<Column> columns = new java.util.ArrayList<>();
  private final SFEntity sfEntity = mock(SFEntity.class);

  @BeforeEach
  void setUp() {
    labels = new HashMap<>();
    serverResolved = new HashSet<>();
    policyStatic = mockStatic(NeoSelectorPolicy.class);
    policyStatic.when(() -> NeoSelectorPolicy.serverResolvedFieldNames(sfEntity))
        .thenAnswer(inv -> serverResolved);
    labelsStatic = mockStatic(McpSchemaFieldBuilder.class);
    labelsStatic.when(() -> McpSchemaFieldBuilder.loadFieldLabels(any(), any()))
        .thenAnswer(inv -> labels);
    callerRequired = new HashSet<>();
    queryStatic = mockStatic(McpQuerySupport.class);
    queryStatic.when(() -> McpQuerySupport.propertyNames(any(), any(), any()))
        .thenAnswer(inv -> callerRequired);
    adTab = mock(Tab.class);
    Table table = mock(Table.class);
    when(adTab.getTable()).thenReturn(table);
    when(table.getDBTableName()).thenReturn(TABLE);
    when(table.getADColumnList()).thenReturn(columns);
    entity = mock(Entity.class);
  }

  @AfterEach
  void tearDown() {
    queryStatic.close();
    labelsStatic.close();
    policyStatic.close();
  }

  /** Adds an AD column and the DAL property that backs it. */
  private void column(String dbName, String prop, boolean mandatory, boolean active,
      String adName) {
    Column col = mock(Column.class);
    when(col.getDBColumnName()).thenReturn(dbName);
    when(col.isMandatory()).thenReturn(mandatory);
    when(col.isActive()).thenReturn(active);
    when(col.getName()).thenReturn(adName);
    columns.add(col);
    Property property = mock(Property.class);
    when(property.getName()).thenReturn(prop);
    when(entity.getPropertyByColumnName(dbName)).thenReturn(property);
    when(entity.getPropertyByColumnName(dbName, false)).thenReturn(property);
  }

  private JSONObject reject(JSONObject body, Set<String> systemColumns) throws Exception {
    return McpWriteRequestSupport.rejectClearedMandatoryFields(body, adTab, entity, systemColumns,
        new HashSet<>(), sfEntity, LANG);
  }

  private JSONObject reject(JSONObject body, String lang) throws Exception {
    return McpWriteRequestSupport.rejectClearedMandatoryFields(body, adTab, entity,
        new HashSet<>(), new HashSet<>(), sfEntity, lang);
  }

  private JSONObject reject(JSONObject body) throws Exception {
    return reject(body, new HashSet<>());
  }

  @Test
  @DisplayName("a mandatory field sent as null is refused with the validation envelope")
  void nullOnMandatoryIsRefused() throws Exception {
    column("DateX", "dateX", true, true, "Date X");
    JSONObject error = reject(new JSONObject().put("dateX", JSONObject.NULL));

    assertNotNull(error);
    assertEquals(422, error.getInt("status"));
    assertEquals("validation_error", error.getString("error"));
    assertTrue(error.getString("detail").contains("dateX"), error.getString("detail"));
    JSONObject item = error.getJSONArray("missingFields").getJSONObject(0);
    assertEquals("dateX", item.getString("name"));
    assertEquals("DateX", item.getString("column"));
    assertTrue(error.has("hint"));
  }

  @Test
  @DisplayName("a mandatory field sent as an empty string is refused")
  void emptyStringOnMandatoryIsRefused() throws Exception {
    column("DateX", "dateX", true, true, "Date X");
    assertNotNull(reject(new JSONObject().put("dateX", "")));
  }

  @Test
  @DisplayName("a mandatory field the caller did not send is left alone")
  void absentMandatoryIsNotRefused() throws Exception {
    column("DateX", "dateX", true, true, "Date X");
    assertNull(reject(new JSONObject().put("other", "v")));
  }

  @Test
  @DisplayName("a mandatory field sent with a value passes")
  void valuedMandatoryPasses() throws Exception {
    column("DateX", "dateX", true, true, "Date X");
    assertNull(reject(new JSONObject().put("dateX", "2026-11-01")));
  }

  @Test
  @DisplayName("an optional field may be cleared")
  void optionalMayBeCleared() throws Exception {
    column("NoteX", "noteX", false, true, "Note X");
    assertNull(reject(new JSONObject().put("noteX", JSONObject.NULL)));
  }

  @Test
  @DisplayName("an inactive mandatory column is ignored")
  void inactiveColumnIsIgnored() throws Exception {
    column("DateX", "dateX", true, false, "Date X");
    assertNull(reject(new JSONObject().put("dateX", JSONObject.NULL)));
  }

  @Test
  @DisplayName("server-resolved fields are not the caller's to keep")
  void serverResolvedFieldIsExcluded() throws Exception {
    column("LocX", "locX", true, true, "Loc X");
    serverResolved.add("locX");
    assertNull(reject(new JSONObject().put("locX", JSONObject.NULL)));
  }

  @Test
  @DisplayName("the primary key and the system columns are excluded")
  void primaryKeyAndSystemColumnsAreExcluded() throws Exception {
    column(TABLE + "_ID", "id", true, true, "Id");
    column("Created", "creationDate", true, true, "Created");
    JSONObject body = new JSONObject().put("id", JSONObject.NULL)
        .put("creationDate", JSONObject.NULL);
    assertNull(reject(body, Set.of("CREATED")));
  }

  @Test
  @DisplayName("the label is the user's language field label")
  void labelIsLocalized() throws Exception {
    column("DateX", "dateX", true, true, "Date X");
    labels.put("DATEX", new String[] { "Fecha X", "desc" });
    JSONObject error = reject(new JSONObject().put("dateX", JSONObject.NULL));

    assertEquals("Fecha X",
        error.getJSONArray("missingFields").getJSONObject(0).getString("label"));
    assertTrue(error.getString("detail").contains("Fecha X"), error.getString("detail"));
    labelsStatic.verify(() -> McpSchemaFieldBuilder.loadFieldLabels(adTab, LANG));
  }

  @Test
  @DisplayName("without a field label the AD column name is the label")
  void labelFallsBackToAdName() throws Exception {
    column("DateX", "dateX", true, true, "Date X");
    JSONObject error = reject(new JSONObject().put("dateX", JSONObject.NULL));
    assertEquals("Date X",
        error.getJSONArray("missingFields").getJSONObject(0).getString("label"));
  }

  @Test
  @DisplayName("every cleared field is named, the untouched ones are not")
  void everyClearedFieldIsNamed() throws Exception {
    column("DateX", "dateX", true, true, "Date X");
    column("DateY", "dateY", true, true, "Date Y");
    column("DateZ", "dateZ", true, true, "Date Z");
    JSONObject error = reject(new JSONObject().put("dateX", JSONObject.NULL)
        .put("dateY", "").put("dateZ", "2026-11-01"));
    JSONArray missing = error.getJSONArray("missingFields");
    assertEquals(2, missing.length());
    assertTrue(!error.getString("detail").contains("dateZ"));
  }

  @Test
  @DisplayName("a null body or a null entity is a no-op")
  void nullInputsAreNoOps() throws Exception {
    assertNull(McpWriteRequestSupport.rejectClearedMandatoryFields(null, adTab, entity,
        new HashSet<>(), new HashSet<>(), sfEntity, LANG));
    assertNull(McpWriteRequestSupport.rejectClearedMandatoryFields(new JSONObject(), adTab, null,
        new HashSet<>(), new HashSet<>(), sfEntity, LANG));
  }

  @Test
  @DisplayName("OBS-1: the detail and the hint come from the message catalog in the user's language")
  void messagesFollowTheLanguage() throws Exception {
    column("DateX", "dateX", true, true, "Date X");
    labels.put("DATEX", new String[] { "Fecha X", "desc" });
    JSONObject body = new JSONObject().put("dateX", JSONObject.NULL);

    JSONObject es = reject(body, "es_ES");
    assertEquals("No se pueden vaciar los campos obligatorios: dateX (Fecha X)",
        es.getString("detail"));
    assertTrue(es.getString("hint").startsWith("Estos campos son obligatorios"));

    JSONObject ar = reject(body, "es_AR");
    assertEquals(es.getString("detail"), ar.getString("detail"));

    JSONObject en = reject(body, "en_US");
    assertEquals("Required fields cannot be cleared: dateX (Fecha X)", en.getString("detail"));
    assertTrue(en.getString("hint").startsWith("These fields are required"));
  }

  @Test
  @DisplayName("OBS-1: the envelope keeps its status, error code and cleared-field list")
  void envelopeShapeIsUnchanged() throws Exception {
    column("DateX", "dateX", true, true, "Date X");
    column("DateY", "dateY", true, true, "Date Y");
    JSONObject error = reject(new JSONObject().put("dateX", JSONObject.NULL).put("dateY", ""),
        "es_ES");
    assertEquals(McpConstants.STATUS_UNPROCESSABLE, error.getInt(McpConstants.KEY_STATUS));
    assertEquals(McpConstants.ERROR_VALIDATION, error.getString(McpConstants.KEY_ERROR));
    assertEquals(2, error.getJSONArray(McpConstants.KEY_MISSING_FIELDS).length());
    assertTrue(error.getString("detail").contains("dateX")
        && error.getString("detail").contains("dateY"));
  }

  @Test
  @DisplayName("OBS-1: both messages are AD_MESSAGE rows whose text matches the English catalog")
  void messagesAreDeclaredInSourcedata() throws Exception {
    String xml = new String(java.nio.file.Files.readAllBytes(
        McpConfigSourcedataTest.sourcedataDir().resolve("AD_MESSAGE.xml")),
        java.nio.charset.StandardCharsets.UTF_8);
    for (String key : List.of(McpWriteRequestSupport.MSG_REQUIRED_CLEARED,
        McpWriteRequestSupport.MSG_REQUIRED_CLEARED_HINT)) {
      assertTrue(xml.contains("<VALUE><![CDATA[" + key + "]]></VALUE>"), key);
    }
    assertTrue(xml.contains("<![CDATA[Required fields cannot be cleared: %0]]>"));
    // Hermetic: the catalog is read directly, no database read involved.
    assertEquals("Required fields cannot be cleared: %0",
        ResourceBundleReader.english("ETGO_RequiredFieldsCleared").replace("{0}", "%0"));
    assertTrue(xml.contains("<![CDATA[" + ResourceBundleReader.english(
        "ETGO_RequiredFieldsClearedHint") + "]]>"));
  }

  // ── ETP-6988: caller-required fields AD leaves optional ──────────────────

  private JSONArray validate(JSONObject body, SFEntity entityConfig) {
    return McpWriteRequestSupport.validateMandatoryFields(body, adTab, entity, new HashSet<>(),
        new HashSet<>(), entityConfig,
        mock(org.apache.logging.log4j.Logger.class));
  }

  @SuppressWarnings("unchecked")
  @Test
  @DisplayName("create names a caller-required nullable field that has no value")
  void createNamesAMissingCallerRequiredField() throws Exception {
    column("AccX", "accX", false, true, "Acc X");
    column("NoteX", "noteX", false, true, "Note X");
    callerRequired.add("accX");

    JSONArray missing = validate(new JSONObject(), sfEntity);

    assertEquals(1, missing.length());
    assertEquals("accX", missing.getJSONObject(0).getString("name"));
    assertEquals("AccX", missing.getJSONObject(0).getString("column"));
    org.mockito.ArgumentCaptor<java.util.function.Predicate<McpFieldView>> accepted =
        org.mockito.ArgumentCaptor.forClass(java.util.function.Predicate.class);
    queryStatic.verify(() -> McpQuerySupport.propertyNames(
        org.mockito.ArgumentMatchers.eq(sfEntity), org.mockito.ArgumentMatchers.eq(adTab),
        accepted.capture()));
    McpFieldView view = mock(McpFieldView.class);
    when(view.isCallerRequired()).thenReturn(true);
    assertTrue(accepted.getValue().test(view), "the set must be the caller-required fields");

    assertEquals(0, validate(new JSONObject().put("accX", "ACC-1"), sfEntity).length());
  }

  @Test
  @DisplayName("create reads no configuration without an entity row or without a nullable gap")
  void createReadsTheConfigurationOnlyWhenNeeded() throws Exception {
    column("AccX", "accX", false, true, "Acc X");
    callerRequired.add("accX");

    assertEquals(0, validate(new JSONObject(), null).length());
    assertEquals(0, validate(new JSONObject().put("accX", "ACC-1"), sfEntity).length());

    queryStatic.verifyNoInteractions();
  }

  @Test
  @DisplayName("update refuses clearing a caller-required field, not omitting it")
  void updateRefusesClearingACallerRequiredField() throws Exception {
    column("AccX", "accX", false, true, "Acc X");
    callerRequired.add("accX");

    JSONObject error = reject(new JSONObject().put("accX", JSONObject.NULL));

    assertNotNull(error);
    assertEquals(422, error.getInt("status"));
    assertEquals("accX",
        error.getJSONArray("missingFields").getJSONObject(0).getString("name"));
    assertNull(reject(new JSONObject().put("other", "v")));
  }

  @Test
  @DisplayName("a mandatory text field sent blank is refused")
  void blankStringOnMandatoryIsRefused() throws Exception {
    column("NameX", "nameX", true, true, "Name X");
    JSONObject error = reject(new JSONObject().put("nameX", "   "));
    assertNotNull(error);
    assertEquals(422, error.getInt("status"));
  }

  private JSONObject rejectMissing(JSONObject body) throws Exception {
    return McpCallerRequiredFields.rejectMissing(body, adTab, entity,
        new HashSet<>(), sfEntity);
  }

  @Test
  @DisplayName("a batch operation omitting a caller-required field gets the 422 naming it")
  void batchOperationMissingACallerRequiredFieldIsRefused() throws Exception {
    column("AccX", "accX", false, true, "Acc X");
    callerRequired.add("accX");
    labels.put("ACCX", new String[] { "Cuenta X", "desc" });

    JSONObject error = rejectMissing(new JSONObject());

    assertNotNull(error);
    assertEquals(McpConstants.STATUS_UNPROCESSABLE, error.getInt(McpConstants.KEY_STATUS));
    assertEquals(McpConstants.ERROR_VALIDATION, error.getString(McpConstants.KEY_ERROR));
    JSONObject item = error.getJSONArray(McpConstants.KEY_MISSING_FIELDS).getJSONObject(0);
    assertEquals("accX", item.getString("name"));
    assertEquals("Cuenta X", item.getString("label"));
    assertNull(rejectMissing(new JSONObject().put("accX", "ACC-1")));
  }

  @Test
  @DisplayName("etendo_batch runs the caller-required check after the write gates")
  void batchRunsTheCallerRequiredCheck() {
    String body = McpSourceScanner.stripComments(
        McpSourceScanner.methodBody(McpSourceScanner.read(ROUTER), "preprocessBatchOperation"));
    int gates = body.indexOf("applyWriteGatesToDalBody(");
    int check = body.indexOf("McpCallerRequiredFields.rejectMissing(");
    assertTrue(gates >= 0 && check > gates,
        "expected applyWriteGatesToDalBody < McpCallerRequiredFields.rejectMissing");
    assertTrue(body.substring(check).contains("toMcpBatchPreflightFailure(requiredError"),
        "the refusal must fail the batch");
  }

  // ── wiring: MCP update only ──────────────────────────────────────────────

  private static final String ROUTER = "com/etendoerp/go/mcp/McpToolRouter.java";

  @Test
  @DisplayName("handleUpdate runs the check after the type coercion and before the pre-hook")
  void updateRunsTheCheckInPlace() {
    String body = McpSourceScanner.stripComments(
        McpSourceScanner.methodBody(McpSourceScanner.read(ROUTER), "handleUpdate"));
    int coerce = body.indexOf("coerceFieldTypes(");
    int check = body.indexOf("rejectClearedMandatoryFields(");
    int preHook = body.indexOf("NeoExtensionDispatcher.dispatch(");
    assertTrue(coerce >= 0 && check > coerce && preHook > check,
        "expected coerceFieldTypes < rejectClearedMandatoryFields < pre-hook dispatch");
  }

  @Test
  @DisplayName("create, REST CRUD and batch never run it (MCP update only)")
  void onlyTheMcpUpdateRunsIt() {
    String router = McpSourceScanner.stripComments(McpSourceScanner.read(ROUTER));
    assertEquals(1, router.split("rejectClearedMandatoryFields\\(", -1).length - 1,
        "the router must call it exactly once, from handleUpdate");
    for (String rest : List.of("com/etendoerp/go/schemaforge/NeoCrudHandler.java",
        "com/etendoerp/go/schemaforge/BatchService.java")) {
      assertTrue(!McpSourceScanner.read(rest).contains("rejectClearedMandatoryFields"), rest);
    }
  }

  /** Reads the English message catalog straight from the bundle (no database, no fallback). */
  private static final class ResourceBundleReader {
    static String english(String key) {
      return java.util.ResourceBundle.getBundle(
          "com.etendoerp.go.schemaforge.messages.neo_hints", java.util.Locale.ENGLISH,
          java.util.ResourceBundle.Control.getNoFallbackControl(
              java.util.ResourceBundle.Control.FORMAT_PROPERTIES)).getString(key);
    }
  }
  // ── ETP-6284: a customized selector's field is named with its options ────────────────────

  @Test
  @DisplayName("one missing field served by the entity's own selector gets field and options")
  void aSingleMissingCustomizedFieldIsNamedWithItsOptions() throws Exception {
    JSONObject error = new JSONObject().put("hint", "Provide these fields.")
        .put("missingFields", new JSONArray().put(new JSONObject().put("name", "tax")));
    JSONArray options = new JSONArray()
        .put(new JSONObject().put("id", "tax-imp").put("label", "Importaciones 21%"));
    try (MockedStatic<com.etendoerp.go.schemaforge.NeoReferenceSelectorValidation> validation =
        mockStatic(com.etendoerp.go.schemaforge.NeoReferenceSelectorValidation.class,
            org.mockito.Mockito.CALLS_REAL_METHODS)) {
      validation.when(() -> com.etendoerp.go.schemaforge.NeoReferenceSelectorValidation
          .customizedOptions(any(), org.mockito.ArgumentMatchers.eq("tax"), any()))
          .thenReturn(options);

      McpRefusalOptions.attachCustomizedOptions(error, sfEntity,
          new JSONObject().put("tax", JSONObject.NULL).put("invoice", "INV-1"), "INV-1");

      assertEquals("tax", error.getString("field"));
      assertEquals("tax-imp", error.getJSONArray("options").getJSONObject(0).getString("id"));
      assertTrue(error.getString("hint").contains("'options'"));
      validation.verify(() -> com.etendoerp.go.schemaforge.NeoReferenceSelectorValidation
          .customizedOptions(any(), org.mockito.ArgumentMatchers.eq("tax"),
              org.mockito.ArgumentMatchers.eq(Map.of("invoice", "INV-1", "parentId", "INV-1"))));
    }
  }

  @Test
  @DisplayName("a generic selector or several missing fields leave the refusal as it was")
  void aGenericOrMultiFieldRefusalIsUnchanged() throws Exception {
    JSONObject single = new JSONObject()
        .put("missingFields", new JSONArray().put(new JSONObject().put("name", "product")));
    JSONObject several = new JSONObject().put("missingFields", new JSONArray()
        .put(new JSONObject().put("name", "a")).put(new JSONObject().put("name", "b")));

    McpRefusalOptions.attachCustomizedOptions(single, sfEntity, new JSONObject(), null);
    McpRefusalOptions.attachCustomizedOptions(several, sfEntity, new JSONObject(), null);
    McpRefusalOptions.attachCustomizedOptions(null, sfEntity, null, null);

    assertNull(single.opt("options"));
    assertNull(single.opt("field"));
    assertNull(several.opt("field"));
  }

  @Test
  @DisplayName("both MCP required-field refusals attach the options")
  void bothRequiredFieldRefusalsAttachTheOptions() {
    String source = McpSourceScanner.read("com/etendoerp/go/mcp/McpToolRouter.java");
    assertTrue(McpSourceScanner.methodBody(source, "handleCreate")
        .contains("attachCustomizedOptions(errorObj"));
    assertTrue(McpSourceScanner.methodBody(source, "handleUpdate")
        .contains("attachCustomizedOptions(clearedError"));
  }
  /**
   * QA: the appended sentence ran into the generic hint ("…for foreignKey fields 'options' lists…")
   * and stayed English under an es_ES request. It is joined with a sentence break and follows the
   * request language.
   */
  @Test
  @DisplayName("the options sentence is joined with a break and follows the request language")
  void theOptionsSentenceIsJoinedAndLocalized() throws Exception {
    JSONArray options = new JSONArray().put(new JSONObject().put("id", "tax-imp").put("label", "x"));
    try (MockedStatic<com.etendoerp.go.schemaforge.NeoReferenceSelectorValidation> validation =
        mockStatic(com.etendoerp.go.schemaforge.NeoReferenceSelectorValidation.class,
            org.mockito.Mockito.CALLS_REAL_METHODS);
        MockedStatic<com.etendoerp.go.schemaforge.util.NeoLanguage> language =
            mockStatic(com.etendoerp.go.schemaforge.util.NeoLanguage.class)) {
      validation.when(() -> com.etendoerp.go.schemaforge.NeoReferenceSelectorValidation
          .customizedOptions(any(), any(), any())).thenReturn(options);
      language.when(com.etendoerp.go.schemaforge.util.NeoLanguage::requestCode).thenReturn("en_US");
      JSONObject create = missingTax("Provide these fields in the request, or use etendo_selectors "
          + "to find valid values for foreignKey fields");
      McpRefusalOptions.attachCustomizedOptions(create, sfEntity, new JSONObject(), null);

      language.when(com.etendoerp.go.schemaforge.util.NeoLanguage::requestCode).thenReturn("es_ES");
      JSONObject update = missingTax("Envía un valor.");
      McpRefusalOptions.attachCustomizedOptions(update, sfEntity, new JSONObject(), null);

      assertEquals("Provide these fields in the request, or use etendo_selectors to find valid "
          + "values for foreignKey fields. 'options' lists the first values the selector of 'tax' "
          + "offers.", create.getString("hint"));
      assertEquals("Envía un valor. 'options' enumera los primeros valores que ofrece el selector "
          + "de 'tax'.", update.getString("hint"));
    }
  }

  private static JSONObject missingTax(String hint) throws Exception {
    return new JSONObject().put("hint", hint)
        .put("missingFields", new JSONArray().put(new JSONObject().put("name", "tax")));
  }
}
