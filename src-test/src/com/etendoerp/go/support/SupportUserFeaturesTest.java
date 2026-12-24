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
package com.etendoerp.go.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import com.etendoerp.go.attributes.CustomFieldsFlag;
import com.etendoerp.go.featureflags.FeatureFlagContext;
import com.etendoerp.go.featureflags.GoFeatureFlags;

/**
 * The product features of the user (flag {@code support-user-features}): the catalogue (which flags are product
 * flags and which never leave), the state per account, and the link between roadmap items and flags (by Jira key,
 * then by a strict name match). The real evaluator reads {@code custom-fields} from {@link CustomFieldsFlag} (per
 * tenant) and every other flag from {@link GoFeatureFlags} (per account).
 *
 * @covers com.etendoerp.go.support.SupportUserFeatures
 */
class SupportUserFeaturesTest {

  private SupportUserFeatures.Catalog original = SupportUserFeatures.catalog.get();
  private java.util.function.BiFunction<String, String, SupportUserFeatures.Evaluator> originalEvaluators = SupportUserFeatures.evaluators.get();

  @AfterEach
  void restore() {
    SupportUserFeatures.catalog.set(original);
    SupportUserFeatures.evaluators.set(originalEvaluators);
  }

  private static JSONObject item(String title, String description) throws Exception {
    JSONObject o = new JSONObject().put("tipo", "roadmap").put("titulo", title).put("estado", "en desarrollo");
    return description == null ? o : o.put("descripcion", description);
  }

  private static SupportUserFeatures.Evaluator only(String... on) {
    Set<String> keys = Set.of(on);
    return keys::contains;
  }

  @Test
  @DisplayName("The shipped catalogue lists product flags with a title and never an internal one")
  void shippedCatalogue() {
    SupportUserFeatures.Catalog c = SupportUserFeatures.loadResource();
    assertFalse(c.features.isEmpty());
    Set<String> keys = new HashSet<>();
    for (SupportUserFeatures.Feature f : c.features) {
      assertTrue(keys.add(f.key), "repeated: " + f.key);
      assertFalse(f.title.isBlank(), f.key);
      assertFalse(c.isInternal(f.key), "internal flag listed: " + f.key);
    }
    assertTrue(keys.contains(GoFeatureFlags.FLAG_SEPA_REMITTANCES));
    assertTrue(keys.contains(GoFeatureFlags.FLAG_PRODUCT_MOVEMENTS_TAB));
  }

  @Test
  @DisplayName("Every FLAG_ constant of GoFeatureFlags is a listed product flag or an internal one (a new flag forces the decision), and every listed key exists")
  void everyFlagIsDecided() throws Exception {
    SupportUserFeatures.Catalog c = SupportUserFeatures.loadResource();
    Set<String> listed = new HashSet<>();
    c.features.forEach(f -> listed.add(f.key));
    Set<String> declared = new HashSet<>();
    for (Field field : GoFeatureFlags.class.getFields()) {
      if (field.getName().startsWith("FLAG_") && Modifier.isStatic(field.getModifiers()) && field.getType() == String.class) {
        String key = (String) field.get(null);
        declared.add(key);
        assertTrue(listed.contains(key) || c.isInternal(key),
            key + " is neither in product-features.json nor internal (internalPrefixes): decide it");
      }
    }
    for (String key : listed) {
      assertTrue(declared.contains(key), key + " is listed but GoFeatureFlags declares no FLAG_ constant for it");
    }
  }

  @Test
  @DisplayName("list: key, enabled, jira and title of each product flag, evaluated per flag, and nothing else")
  void listsTheState() throws Exception {
    JSONArray out = SupportUserFeatures.list(only(GoFeatureFlags.FLAG_SEPA_REMITTANCES));
    assertEquals(SupportUserFeatures.catalog.get().features.size(), out.length());
    boolean sawOn = false;
    for (int i = 0; i < out.length(); i++) {
      JSONObject o = out.getJSONObject(i);
      Set<String> names = new HashSet<>();
      o.keys().forEachRemaining(k -> names.add((String) k));
      assertTrue(Set.of("key", "enabled", "jira", "title").containsAll(names), names.toString());
      assertFalse(o.getString("title").isBlank());
      if (o.getString("key").equals(GoFeatureFlags.FLAG_SEPA_REMITTANCES)) {
        assertTrue(o.getBoolean("enabled"));
        assertEquals("Remesas de cobros y pagos", o.getString("title"));
        assertEquals("ETP-6148", o.getString("jira"));
        sawOn = true;
      } else {
        assertFalse(o.getBoolean("enabled"), o.getString("key"));
      }
    }
    assertTrue(sawOn);
  }

  @Test
  @DisplayName("A failing evaluation reads as off; an internal key or a malformed entry of the catalogue is dropped")
  void failuresAndInternalKeys() throws Exception {
    SupportUserFeatures.catalog.set(SupportUserFeatures.parse("{\"internalPrefixes\":[\"support-\"],\"features\":["
        + "{\"key\":\"support-roadmap-tool\",\"title\":\"Interno\"},{\"key\":\"x-feature\"},"
        + "{\"key\":\"alpha\",\"title\":\"Función alfa\",\"jira\":\"ETP-1\"},{\"key\":\"alpha\",\"title\":\"Repetida\"}]}"));
    JSONArray out = SupportUserFeatures.list(key -> {
      throw new IllegalStateException("control plane down");
    });
    assertEquals(1, out.length());
    assertEquals("alpha", out.getJSONObject(0).getString("key"));
    assertFalse(out.getJSONObject(0).getBoolean("enabled"));
  }

  @Test
  @DisplayName("By Jira key: the flag's own key or one of its other keys, in the title or the description")
  void matchesByKey() {
    assertEquals(GoFeatureFlags.FLAG_PRODUCT_MOVEMENTS_TAB,
        SupportUserFeatures.match("Historial de Movimiento por Producto (ETP-5908)", null).key);
    assertEquals(GoFeatureFlags.FLAG_PRODUCT_MOVEMENTS_TAB, SupportUserFeatures.match("Algo con otro nombre", "ver ETP-5889 para el detalle").key);
    assertEquals(GoFeatureFlags.FLAG_SEPA_REMITTANCES, SupportUserFeatures.match("Remesas SEPA (ETP-6148)", null).key);
    assertEquals(GoFeatureFlags.FLAG_SEPA_REMITTANCES, SupportUserFeatures.match("Nombre distinto", "Épica ETP-6068").key);
  }

  @Test
  @DisplayName("Two flags for one key is no match, and a key that is not a flag's falls back to the name")
  void ambiguousAndUnknownKeys() throws Exception {
    SupportUserFeatures.catalog.set(SupportUserFeatures.parse("{\"internalPrefixes\":[],\"features\":["
        + "{\"key\":\"a\",\"title\":\"Función alfa\",\"jira\":\"ETP-1\"},{\"key\":\"b\",\"title\":\"Función beta\",\"jira\":\"ETP-1\"}]}"));
    assertNull(SupportUserFeatures.match("Función alfa (ETP-1)", null));
    assertEquals("a", SupportUserFeatures.match("Función alfa (ETP-99)", null).key);
  }

  @Test
  @DisplayName("By name, with no key: the item title covers the whole flag title; the same words in another order or case still match")
  void matchesByName() {
    assertEquals(GoFeatureFlags.FLAG_SEPA_REMITTANCES, SupportUserFeatures.match("Remesas de cobros y pagos", null).key);
    assertEquals(GoFeatureFlags.FLAG_SEPA_REMITTANCES, SupportUserFeatures.match("REMESAS DE COBROS Y PAGOS", null).key);
    assertEquals(GoFeatureFlags.FLAG_PRODUCT_MOVEMENTS_TAB, SupportUserFeatures.match("Historial de movimientos por producto", null).key);
    assertEquals(GoFeatureFlags.FLAG_CUSTOM_FIELDS, SupportUserFeatures.match("Campos personalizados", null).key);
  }

  @Test
  @DisplayName("By name, conservative: sharing a generic word, covering only part of the flag title or adding other specific words is no match")
  void nameMatchIsStrict() {
    assertNull(SupportUserFeatures.match("Pagos con tarjeta en el portal", null));
    assertNull(SupportUserFeatures.match("Portal de proveedores", null));
    assertNull(SupportUserFeatures.match("Remesas", null));
    assertNull(SupportUserFeatures.match("Importación de facturas", null));
    assertNull(SupportUserFeatures.match("Remesas de pago internacionales", null));
    assertNull(SupportUserFeatures.match("Historial de precios por producto", null));
    assertNull(SupportUserFeatures.match("Multimoneda en cuentas bancarias", null));
    assertNull(SupportUserFeatures.match("", null));
    assertNull(SupportUserFeatures.match(null, null));
  }

  @Test
  @DisplayName("annotate: a matched item gets flag and enabledForUser; the others are left exactly as they are")
  void annotatesItems() throws Exception {
    JSONArray items = new JSONArray()
        .put(item("Remesas de cobros y pagos", "Generar remesas"))
        .put(item("Historial de Movimiento por Producto (ETP-5908)", null))
        .put(item("Multimoneda en cuentas bancarias", null));
    String untouched = items.getJSONObject(2).toString();

    SupportUserFeatures.annotate(items, only(GoFeatureFlags.FLAG_SEPA_REMITTANCES));

    assertEquals(GoFeatureFlags.FLAG_SEPA_REMITTANCES, items.getJSONObject(0).getString("flag"));
    assertTrue(items.getJSONObject(0).getBoolean("enabledForUser"));
    assertEquals(GoFeatureFlags.FLAG_PRODUCT_MOVEMENTS_TAB, items.getJSONObject(1).getString("flag"));
    assertFalse(items.getJSONObject(1).getBoolean("enabledForUser"));
    assertEquals(untouched, items.getJSONObject(2).toString());
    SupportUserFeatures.annotate(null, only());
  }

  private static boolean listedState(JSONArray list, String key) throws Exception {
    for (int i = 0; i < list.length(); i++) {
      if (key.equals(list.getJSONObject(i).getString("key"))) {
        return list.getJSONObject(i).getBoolean("enabled");
      }
    }
    throw new AssertionError(key + " is not listed");
  }

  @Test
  @DisplayName("Real evaluator: custom-fields is the tenant answer of CustomFieldsFlag in list and annotate, never asked to GoFeatureFlags")
  void customFieldsFollowsTheTenantAnswer() throws Exception {
    for (boolean on : new boolean[] {true, false}) {
      try (MockedStatic<CustomFieldsFlag> customFields = mockStatic(CustomFieldsFlag.class);
          MockedStatic<GoFeatureFlags> flags = mockStatic(GoFeatureFlags.class)) {
        customFields.when(CustomFieldsFlag::isEnabled).thenReturn(on);
        flags.when(() -> GoFeatureFlags.isEnabled(any(), any())).thenReturn(!on);
        SupportUserFeatures.Evaluator evaluator = SupportUserFeatures.forAccount("employee@example.com", "CLIENT-9");
        JSONArray items = new JSONArray().put(item("Campos personalizados", null));

        boolean listed = listedState(SupportUserFeatures.list(evaluator), GoFeatureFlags.FLAG_CUSTOM_FIELDS);
        SupportUserFeatures.annotate(items, evaluator);

        assertEquals(on, listed);
        assertEquals(GoFeatureFlags.FLAG_CUSTOM_FIELDS, items.getJSONObject(0).getString("flag"));
        assertEquals(on, items.getJSONObject(0).getBoolean("enabledForUser"));
        flags.verify(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_CUSTOM_FIELDS), any()), never());
      }
    }
  }

  @Test
  @DisplayName("Real evaluator: any other flag is asked to GoFeatureFlags with the account email and the tenant")
  void otherFlagsStayPerAccount() {
    try (MockedStatic<GoFeatureFlags> flags = mockStatic(GoFeatureFlags.class)) {
      flags.when(() -> GoFeatureFlags.isEnabled(any(), any())).thenReturn(true);

      assertTrue(SupportUserFeatures.forAccount("employee@example.com", "CLIENT-9")
          .enabled(GoFeatureFlags.FLAG_SEPA_REMITTANCES));

      ArgumentCaptor<FeatureFlagContext> context = ArgumentCaptor.forClass(FeatureFlagContext.class);
      flags.verify(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_SEPA_REMITTANCES), context.capture()));
      assertEquals("employee@example.com",
          context.getValue().getAttributes().get(FeatureFlagContext.ATTRIBUTE_EMAIL));
      assertEquals("CLIENT-9", context.getValue().getAttributes().get(FeatureFlagContext.ATTRIBUTE_CLIENT_ID));
    }
  }

  @Test
  @DisplayName("jiraKeys reads every key of the texts once")
  void readsKeys() {
    assertEquals(new ArrayList<>(List.of("ETP-5908", "EGS-12")),
        new ArrayList<>(SupportUserFeatures.jiraKeys("Historial (ETP-5908)", "ver EGS-12 y ETP-5908", null)));
    assertSame(0, SupportUserFeatures.jiraKeys("sin clave, etp-1 en minúsculas y ABC123").size());
  }
}
