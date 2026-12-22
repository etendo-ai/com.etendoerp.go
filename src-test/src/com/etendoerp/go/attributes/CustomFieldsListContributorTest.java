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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.ui.Tab;

import com.etendoerp.go.featureflags.GoFeatureFlags;
import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoListNarrowing;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoRefusalException;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * The {@code _distinct} value fetch of the custom-fields list contributor (ETP-6832): the toggle point runs first
 * (flag, window, record id, orphan parameter), a refusal is thrown as a {@link NeoRefusalException} carrying the
 * same answer as the list, and an attribute filter narrows the values. New class: {@code CustomFieldsFlagTest}
 * tests the flag gate itself and {@code CustomFieldsWriteContributorTest} the write contributor, neither this one.
 *
 * @covers com.etendoerp.go.attributes.CustomFieldsListContributor
 */
public class CustomFieldsListContributorTest {

  private static final String DEFINITION = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";

  private MockedStatic<GoFeatureFlags> flags;
  private MockedStatic<NeoMessageText> messages;
  private boolean on = true;

  private final CustomFieldsListContributor contributor = new CustomFieldsListContributor();

  @Before
  public void stubTheFlagAndTheMessages() {
    flags = mockStatic(GoFeatureFlags.class);
    flags.when(() -> GoFeatureFlags.isEnabled(any(), any())).thenAnswer(invocation -> on);
    messages = mockStatic(NeoMessageText.class);
    messages.when(() -> NeoMessageText.text(any(String.class))).thenAnswer(i -> i.getArgument(0));
  }

  @After
  public void closeStatics() {
    flags.close();
    messages.close();
  }

  private static Map<String, String> params(String... kv) {
    Map<String, String> m = new HashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put(kv[i], kv[i + 1]);
    }
    return m;
  }

  private static NeoContext context(String spec, String entity, Map<String, String> params) {
    return NeoContext.builder().specName(spec).entityName(entity).httpMethod("GET").queryParams(params).build();
  }

  private static String codeOf(NeoRefusalException refusal) throws Exception {
    return refusal.getResponse().getBody().getJSONObject("error").getString("code");
  }

  @Test
  public void aRequestWithoutAttributeParametersIsNoneAndNeverReadsTheFlag() {
    on = false;

    NeoListNarrowing narrowing = contributor.listNarrowing(
        context("sales-order", "header", params("_distinct", "name")));

    assertSame(NeoListNarrowing.none(), narrowing);
    flags.verifyNoInteractions();
  }

  @Test
  public void withTheFlagOffAnAttributeFilterIsRefusedWith403() throws Exception {
    on = false;

    NeoRefusalException refusal = thrown(NeoRefusalException.class, () -> contributor.listNarrowing(
        context("sales-order", "header", params("attrFilters", "[]"))));

    assertEquals(403, refusal.getResponse().getHttpStatus());
    assertEquals("feature_disabled", codeOf(refusal));
    assertEquals("ETGO_CustomFieldsDisabled", refusal.getMessageKey());
  }

  @Test
  public void aWindowOutsideTheAllowlistIsRefused() throws Exception {
    NeoRefusalException refusal = thrown(NeoRefusalException.class, () -> contributor.listNarrowing(
        context("bank-statement", "header", params("attrFilters", "[]"))));

    assertEquals(400, refusal.getResponse().getHttpStatus());
    assertEquals("custom_fields_window_not_allowed", codeOf(refusal));
  }

  @Test
  public void aRecordIdTogetherWithAttributeFiltersIsRefused() throws Exception {
    NeoRefusalException refusal = thrown(NeoRefusalException.class, () -> contributor.listNarrowing(
        context("sales-order", "header", params("attrFilters", "[]", "id", "REC1"))));

    assertEquals(400, refusal.getResponse().getHttpStatus());
    assertEquals("custom_fields_with_record_id", codeOf(refusal));
  }

  @Test
  public void anOrphanSortDirectionIsRefused() throws Exception {
    NeoRefusalException refusal = thrown(NeoRefusalException.class, () -> contributor.listNarrowing(
        context("sales-order", "header", params("attrSortDir", "desc"))));

    assertEquals(400, refusal.getResponse().getHttpStatus());
    assertEquals("custom_fields_orphan_parameter", codeOf(refusal));
  }

  @Test
  public void malformedAttributeFiltersAreRefusedWithTheInvalidParameterCode() throws Exception {
    try (MockedStatic<ModelProvider> models = mockStatic(ModelProvider.class)) {
      NeoContext context = distinctContextOnAResolvableTab(params("attrFilters", "not-json"), models);

      NeoRefusalException refusal = thrown(NeoRefusalException.class,
          () -> contributor.listNarrowing(context));

      assertEquals(400, refusal.getResponse().getHttpStatus());
      assertEquals("custom_fields_invalid_parameter", codeOf(refusal));
      assertEquals("ETGO_CustomFieldsFiltersNotArray", refusal.getMessageKey());
    }
  }

  @Test
  public void anAttributeSortAloneNarrowsNothing() {
    withAUsableDefinition("N", list -> {
      NeoContext context = NeoContext.builder().specName("sales-order").entityName("header").httpMethod("GET")
          .queryParams(params("attrSortDef", DEFINITION, "attrSortDir", "desc")).adTab(list.getAdTab())
          .sfEntity(list.getSfEntity()).build();

      NeoListNarrowing narrowing = contributor.listNarrowing(context);

      assertNull(narrowing.getPredicate());
      assertTrue(narrowing.getParams().isEmpty());
    });
  }

  // ---- ETP-6828: a condition inside criteria ----

  @Test
  public void theContributorServesTheAttrFilterCriteriaKey() {
    assertEquals("attrFilter", contributor.criteriaKey());
  }

  @Test
  public void aCriteriaConditionWithTheFlagOffIsRefusedWith403() throws Exception {
    on = false;
    NeoContext context = context("sales-order", "header", params());

    NeoRefusalException refusal = thrown(NeoRefusalException.class,
        () -> contributor.criteriaPredicate(context, condition("isNull"), 0));

    assertEquals(403, refusal.getResponse().getHttpStatus());
    assertEquals("feature_disabled", codeOf(refusal));
  }

  @Test
  public void aCriteriaConditionOutsideTheAllowlistOrOnAReadByIdIsRefused() throws Exception {
    NeoRefusalException window = thrown(NeoRefusalException.class, () -> contributor.criteriaPredicate(
        context("bank-statement", "header", params()), condition("isNull"), 0));
    NeoRefusalException byId = thrown(NeoRefusalException.class, () -> contributor.criteriaPredicate(
        context("sales-order", "header", params("criteria", "{\"attrFilter\":{}}", "id", "REC1")),
        condition("isNull"), 0));

    assertEquals("custom_fields_window_not_allowed", codeOf(window));
    assertEquals("custom_fields_with_record_id", codeOf(byId));
  }

  @Test
  public void theTwentyFirstCriteriaConditionIsRefusedAndTheTwentiethIsNot() throws Exception {
    withAUsableDefinition("N", context -> {
      assertTrue(contributor.criteriaPredicate(context, condition("isNull"), 19).getPredicate()
          .contains("not exists"));

      NeoRefusalException refusal = thrown(NeoRefusalException.class,
          () -> contributor.criteriaPredicate(context, condition("isNull"), 20));

      assertEquals(400, refusal.getResponse().getHttpStatus());
      assertEquals("ETGO_CustomFieldsTooManyFilters", refusal.getMessageKey());
    });
  }

  @Test
  public void anOperatorThatDoesNotFitTheTypeIsRefused() {
    withAUsableDefinition("N", context -> {
      NeoRefusalException refusal = thrown(NeoRefusalException.class,
          () -> contributor.criteriaPredicate(context, condition("iContains"), 0));

      assertEquals(400, refusal.getResponse().getHttpStatus());
      assertEquals("ETGO_CustomFieldsOperatorNotForType", refusal.getMessageKey());
    });
  }

  @Test
  public void theBindsOfCriteriaConditionsNeverCollideWithThoseOfAttrFilters() {
    withAUsableDefinition("N", context -> {
      NeoListNarrowing first = contributor.criteriaPredicate(context, condition("isNull"), 0);
      NeoListNarrowing second = contributor.criteriaPredicate(context, condition("isNull"), 1);
      Map<String, String> twentyFilters = params("attrFilters", "[" + String.join(",",
          java.util.Collections.nCopies(20, String.valueOf(condition("isNull")))) + "]");
      AttributeListHql entries = AttributeListHql.build(AttributeListRequest.parse(twentyFilters,
          id -> new AttributeListRequest.Definition(id, true)), java.util.List.of("ORG"));

      Set<String> fromCriteria = new HashSet<>(first.getParams().keySet());
      fromCriteria.addAll(second.getParams().keySet());
      Set<String> shared = new HashSet<>(fromCriteria);
      shared.retainAll(entries.getCountBinds().keySet());
      assertEquals("only the organizations, with the same value, are shared", 1, shared.size());
      String organizations = shared.iterator().next();
      assertEquals(entries.getCountBinds().get(organizations), first.getParams().get(organizations));
      Set<String> ownFirst = new HashSet<>(first.getParams().keySet());
      ownFirst.retainAll(second.getParams().keySet());
      assertEquals(shared, ownFirst);
    });
  }

  /** {@code listNarrowing} is what a {@code _summary} runs: it must refuse a read by id however the key is spelled. */
  @Test
  public void theNarrowingOfAReadByIdIsRefusedForEverySpellingOfTheLeafKey() throws Exception {
    for (String spelled : new String[] { "{\"attr\\u0046ilter\":{}}", "{attrFilter:{}}", "{'attrFilter':{}}" }) {
      NeoContext context = context("sales-order", "header", params("criteria", spelled, "id", "REC1"));

      NeoRefusalException refusal = thrown(NeoRefusalException.class, () -> contributor.listNarrowing(context));

      assertEquals(spelled, "custom_fields_with_record_id", codeOf(refusal));
    }
  }

  private static JSONObject condition(String operator) {
    try {
      JSONObject condition = new JSONObject().put("definitionId", DEFINITION).put("operator", operator);
      return operator.startsWith("is") && operator.endsWith("Null") ? condition : condition.put("value", "1");
    } catch (JSONException e) {
      throw new AssertionError(e);
    }
  }

  /** Runs {@code test} with a sales-order header list whose one definition, of {@code dataType}, is usable. */
  private static void withAUsableDefinition(String dataType, Consumer<NeoContext> test) {
    try (MockedStatic<ModelProvider> models = mockStatic(ModelProvider.class);
        MockedStatic<OBContext> obContext = mockStatic(OBContext.class);
        MockedStatic<OBDal> dal = mockStatic(OBDal.class)) {
      NeoContext context = distinctContextOnAResolvableTab(params(), models);
      OBContext current = mock(OBContext.class);
      when(current.getReadableOrganizations()).thenReturn(new String[] { "ORG" });
      when(current.getReadableClients()).thenReturn(new String[] { "CLI" });
      obContext.when(OBContext::getOBContext).thenReturn(current);
      ETGOAttrDef definition = mock(ETGOAttrDef.class);
      when(definition.isActive()).thenReturn(true);
      when(definition.getId()).thenReturn(DEFINITION);
      when(definition.getDataType()).thenReturn(dataType);
      SFSpec spec = context.getSfEntity().getETGOSFSpec();
      when(definition.getSpec()).thenReturn(spec);
      Client client = mock(Client.class);
      when(client.getId()).thenReturn("CLI");
      when(definition.getClient()).thenReturn(client);
      OBDal instance = mock(OBDal.class);
      when(instance.get(ETGOAttrDef.class, DEFINITION)).thenReturn(definition);
      dal.when(OBDal::getInstance).thenReturn(instance);
      test.accept(context);
    }
  }

  /** A sales-order header {@code _distinct} context whose tab table maps to a DAL entity with ownership. */
  private static NeoContext distinctContextOnAResolvableTab(Map<String, String> params,
      MockedStatic<ModelProvider> models) {
    Table table = mock(Table.class);
    when(table.getDBTableName()).thenReturn("c_order");
    when(table.getId()).thenReturn("TABLE");
    Tab tab = mock(Tab.class);
    when(tab.getTable()).thenReturn(table);
    Entity entity = mock(Entity.class);
    when(entity.getProperty("id")).thenReturn(mock(Property.class));
    when(entity.getProperty("client")).thenReturn(mock(Property.class));
    when(entity.getProperty("organization")).thenReturn(mock(Property.class));
    ModelProvider provider = mock(ModelProvider.class);
    when(provider.getEntityByTableId("TABLE")).thenReturn(entity);
    models.when(ModelProvider::getInstance).thenReturn(provider);
    SFSpec spec = mock(SFSpec.class);
    when(spec.getId()).thenReturn("SPEC");
    SFEntity sfEntity = mock(SFEntity.class);
    when(sfEntity.getETGOSFSpec()).thenReturn(spec);
    return NeoContext.builder().specName("sales-order").entityName("header").httpMethod("GET")
        .queryParams(params).adTab(tab).sfEntity(sfEntity).build();
  }

  private static <T extends Throwable> T thrown(Class<T> type, Runnable action) {
    try {
      action.run();
    } catch (Throwable t) {
      if (type.isInstance(t)) {
        return type.cast(t);
      }
      throw new AssertionError("Unexpected " + t, t);
    }
    throw new AssertionError("Expected " + type.getSimpleName());
  }
}
