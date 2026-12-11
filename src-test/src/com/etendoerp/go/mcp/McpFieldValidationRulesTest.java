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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.Collections;
import java.util.Map;

import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Column;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.ui.Tab;

import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFField;

/**
 * Which fields' {@code validation} sections {@link McpFieldValidationRules} hands to NEO, read in
 * admin mode: own section only, never from non-sendable or unusable fields.
 *
 * @covers com.etendoerp.go.mcp.McpFieldValidationRules
 */
public class McpFieldValidationRulesTest {

  private MockedStatic<OBDal> obDal;
  private MockedStatic<OBContext> obContext;
  private OBCriteria<SFField> criteria;
  private SFEntity entity;

  @Before
  @SuppressWarnings("unchecked")
  public void setUp() {
    obDal = Mockito.mockStatic(OBDal.class);
    obContext = Mockito.mockStatic(OBContext.class);
    OBDal dal = mock(OBDal.class);
    criteria = mock(OBCriteria.class);
    obDal.when(OBDal::getInstance).thenReturn(dal);
    when(dal.createCriteria(SFField.class)).thenReturn(criteria);
    when(criteria.add(any())).thenReturn(criteria);
    entity = mock(SFEntity.class);
    when(entity.getId()).thenReturn("E1");
  }

  @After
  public void tearDown() {
    McpConfigCache.invalidateAll();
    obDal.close();
    obContext.close();
    Mockito.framework().clearInlineMocks();
  }

  private static SFField field(String qualifier, boolean included, boolean readOnly, String config,
      String defaultValue) {
    SFField field = mock(SFField.class);
    when(field.getJavaQualifier()).thenReturn(qualifier);
    when(field.isIncluded()).thenReturn(included);
    when(field.isReadOnly()).thenReturn(readOnly);
    when(field.getDefaultValue()).thenReturn(defaultValue);
    when(field.get(McpEntityConfig.PROPERTY_MCP_CONFIG)).thenReturn(config);
    return field;
  }

  /** A fresh read of the entity's rules: the per-entity cache is dropped first. */
  private Map<String, JSONObject> rulesOf(SFField... fields) {
    when(criteria.list()).thenReturn(Arrays.asList(fields));
    McpConfigCache.invalidateAll();
    return McpFieldValidationRules.forEntity(entity);
  }

  @Test
  public void readsTheFieldsOwnSectionInAdminMode() {
    Map<String, JSONObject> rules = rulesOf(field("etgoEmail", true, false,
        "{\"fields\":{\"reason\":\"r\"},\"validation\":{\"format\":\"email\",\"later\":1}}", null));

    assertEquals("email", rules.get("etgoEmail").optString("format"));
    obContext.verify(() -> OBContext.setAdminMode(false));
    obContext.verify(OBContext::restorePreviousMode);
  }

  @Test
  public void skipsNotIncludedReadOnlyAndFieldsWithoutSection() {
    Map<String, JSONObject> rules = rulesOf(
        field("a", false, false, "{\"validation\":{\"required\":true}}", null),
        field("b", true, true, "{\"validation\":{\"required\":true}}", null),
        field("c", true, false, "{\"fields\":{\"reason\":\"r\"}}", null),
        field("d", true, false, null, null));

    assertTrue(rules.isEmpty());
  }

  @Test
  public void serverDefaultedFieldKeepsItsRulesExceptRequired() {
    Map<String, JSONObject> rules = rulesOf(field("n", true, false,
        "{\"validation\":{\"required\":true,\"maxLength\":3}}", "'X'"));
    assertFalse(rules.get("n").has("required"));
    assertEquals(3, rules.get("n").optInt("maxLength"));

    SFField withColumnDefault = field("m", true, false,
        "{\"validation\":{\"required\":true}}", null);
    Column column = mock(Column.class);
    when(column.getDefaultValue()).thenReturn("0");
    when(withColumnDefault.getADColumn()).thenReturn(column);
    assertFalse(rulesOf(withColumnDefault).get("m").has("required"));
  }

  @Test
  public void unusableOrMalformedPayloadIsSkippedNotHalfApplied() {
    Map<String, JSONObject> rules = rulesOf(
        field("bad", true, false, "{\"validation\":{\"maxLength\":\"five\"}}", null),
        field("junk", true, false, "not json", null),
        field("good", true, false, "{\"validation\":{\"maxLength\":5}}", null));

    assertEquals(Collections.singleton("good"), rules.keySet());
  }

  @Test
  public void nullEntityYieldsNoRules() {
    assertTrue(McpFieldValidationRules.forEntity(null).isEmpty());
  }

  @Test
  public void fieldWithoutQualifierIsEnforcedUnderItsColumnPropertyName() {
    SFField field = field(null, true, false, "{\"validation\":{\"maxLength\":3}}", null);
    Column column = mock(Column.class);
    when(column.getDBColumnName()).thenReturn("Name");
    when(field.getADColumn()).thenReturn(column);
    Table table = mock(Table.class);
    when(table.getName()).thenReturn("BusinessPartner");
    Tab tab = mock(Tab.class);
    when(tab.getTable()).thenReturn(table);
    when(entity.getADTab()).thenReturn(tab);
    Entity dalEntity = mock(Entity.class);
    Property property = mock(Property.class);
    when(property.getName()).thenReturn("name");
    when(property.isPrimitive()).thenReturn(true);
    doReturn(String.class).when(property).getPrimitiveObjectType();
    when(dalEntity.getPropertyByColumnName("Name", false)).thenReturn(property);
    ModelProvider provider = mock(ModelProvider.class);
    when(provider.getEntity("BusinessPartner", false)).thenReturn(dalEntity);

    try (MockedStatic<ModelProvider> model = Mockito.mockStatic(ModelProvider.class)) {
      model.when(ModelProvider::getInstance).thenReturn(provider);
      assertEquals(3, rulesOf(field).get("name").optInt("maxLength"));
    }
  }

  @Test
  public void fieldWithoutAnyKeyIsReportedNotSilentlyEnforced() {
    assertTrue(rulesOf(field(null, true, false, "{\"validation\":{\"maxLength\":3}}", null))
        .isEmpty());
  }

  /**
   * {@code minLength}/{@code maxLength} are dropped on a column that is not text: the contract
   * derives them from {@code AD_COLUMN.FIELDLENGTH}, a storage size there (an amount's 22, a date's
   * 10). The other constraints of the same field stay.
   */
  @Test
  public void lengthIsDroppedOnANonTextColumnAndKeptOnText() {
    Table table = mock(Table.class);
    when(table.getName()).thenReturn("OrderLine");
    Tab tab = mock(Tab.class);
    when(tab.getTable()).thenReturn(table);
    when(entity.getADTab()).thenReturn(tab);
    Entity dalEntity = mock(Entity.class);
    Property amount = property(dalEntity, "Discount", java.math.BigDecimal.class);
    Property text = property(dalEntity, "Description", String.class);
    when(amount.getName()).thenReturn("discount");
    when(text.getName()).thenReturn("description");
    ModelProvider provider = mock(ModelProvider.class);
    when(provider.getEntity("OrderLine", false)).thenReturn(dalEntity);

    try (MockedStatic<ModelProvider> model = Mockito.mockStatic(ModelProvider.class)) {
      model.when(ModelProvider::getInstance).thenReturn(provider);
      Map<String, JSONObject> rules = rulesOf(
          withColumn(field("discount", true, false,
              "{\"validation\":{\"maxLength\":22,\"minimum\":0,\"maximum\":100}}", null),
              "Discount"),
          withColumn(field("description", true, false,
              "{\"validation\":{\"maxLength\":255}}", null), "Description"));

      assertFalse(rules.get("discount").has("maxLength"));
      assertEquals(100, rules.get("discount").optInt("maximum"));
      assertEquals(255, rules.get("description").optInt("maxLength"));
    }
  }

  /** The rules are read once per entity and read again only after the entry is dropped. */
  @Test
  public void rulesAreCachedPerEntityUntilInvalidated() {
    Map<String, JSONObject> first = rulesOf(
        field("n", true, false, "{\"validation\":{\"maxLength\":3}}", null));

    assertEquals(first, McpFieldValidationRules.forEntity(entity));
    verify(criteria, times(1)).list();

    McpConfigCache.invalidateConfig(McpFieldValidationRules.cacheKey("E1"));
    McpFieldValidationRules.forEntity(entity);
    verify(criteria, times(2)).list();
  }

  private static Property property(Entity dalEntity, String column, Class<?> type) {
    Property property = mock(Property.class);
    when(property.isPrimitive()).thenReturn(true);
    doReturn(type).when(property).getPrimitiveObjectType();
    when(dalEntity.getPropertyByColumnName(column, false)).thenReturn(property);
    return property;
  }

  private static SFField withColumn(SFField field, String dbColumnName) {
    Column column = mock(Column.class);
    when(column.getDBColumnName()).thenReturn(dbColumnName);
    when(field.getADColumn()).thenReturn(column);
    return field;
  }
}
