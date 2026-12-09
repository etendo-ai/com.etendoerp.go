/*
 * *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance with
 * the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License  is  distributed  on  an  "AS IS"
 * basis, WITHOUT WARRANTY OF ANY KIND, either express or implied. See the
 * License for the specific language governing rights and limitations under
 * the License.
 * All portions are Copyright © 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import org.codehaus.jettison.json.JSONObject;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.ui.Tab;

import com.etendoerp.go.mcp.McpFieldValidationRules;
import com.etendoerp.go.schemaforge.data.SFEntity;

/**
 * Production evaluation of the declarative constraints (ETP-4558), bypassing any frontend.
 *
 * @covers com.etendoerp.go.schemaforge.NeoDeclarativeValidation
 */
public class NeoDeclarativeValidationTest {

  private static final UnaryOperator<String> SAME = UnaryOperator.identity();

  private static Map<String, JSONObject> rules(String key, String json) throws Exception {
    Map<String, JSONObject> rules = new LinkedHashMap<>();
    rules.put(key, new JSONObject(json));
    return rules;
  }

  /** The only violation of the field: asserts the list holds exactly one entry (no duplicates). */
  private static String code(Map<String, List<JSONObject>> errors, String key) {
    assertEquals("exactly one violation for " + key, 1, errors.get(key).size());
    return errors.get(key).get(0).optString("code");
  }

  @Test
  public void malformedEmailIsInvalidFormat() throws Exception {
    Map<String, List<JSONObject>> e = NeoDeclarativeValidation.evaluate(
        rules("etgoEmail", "{\"format\":\"email\"}"), SAME,
        new JSONObject("{\"etgoEmail\":\"not-an-email\"}"));
    assertEquals("INVALID_FORMAT", code(e, "etgoEmail"));
    assertEquals("email", e.get("etgoEmail").get(0).optString("format"));
    assertFalse(e.get("etgoEmail").get(0).has("value"));
  }

  @Test
  public void validEmailPasses() throws Exception {
    assertTrue(NeoDeclarativeValidation.evaluate(rules("e", "{\"format\":\"email\"}"), SAME,
        new JSONObject("{\"e\":\"a@b.com\"}")).isEmpty());
  }

  @Test
  public void disallowedSchemeOnPatch() throws Exception {
    Map<String, JSONObject> r = rules("web", "{\"allowedSchemes\":[\"https\"]}");
    assertEquals("DISALLOWED_SCHEME", code(NeoDeclarativeValidation.evaluate(r, SAME,
        new JSONObject("{\"web\":\"javascript:alert(1)\"}")), "web"));
    assertEquals("DISALLOWED_SCHEME", code(NeoDeclarativeValidation.evaluate(r, SAME,
        new JSONObject("{\"web\":\"http://x.com\"}")), "web"));
    assertTrue(NeoDeclarativeValidation.evaluate(r, SAME,
        new JSONObject("{\"web\":\"HTTPS://x.com\"}")).isEmpty());
  }

  @Test
  public void lengthRangeEnumAndRequired() throws Exception {
    assertEquals("TOO_LONG", code(NeoDeclarativeValidation.evaluate(
        rules("n", "{\"maxLength\":3}"), SAME, new JSONObject("{\"n\":\"abcd\"}")), "n"));
    assertEquals("ABOVE_MAXIMUM", code(NeoDeclarativeValidation.evaluate(
        rules("q", "{\"minimum\":0,\"maximum\":10}"), SAME, new JSONObject("{\"q\":11}")),
        "q"));
    assertEquals("BELOW_MINIMUM", code(NeoDeclarativeValidation.evaluate(
        rules("q", "{\"minimum\":0}"), SAME, new JSONObject("{\"q\":-1}")), "q"));
    assertEquals("INVALID_ENUM", code(NeoDeclarativeValidation.evaluate(
        rules("t", "{\"enum\":[\"A\",\"B\"]}"), SAME, new JSONObject("{\"t\":\"C\"}")), "t"));
    assertEquals("REQUIRED", code(NeoDeclarativeValidation.evaluate(
        rules("r", "{\"required\":true}"), SAME, new JSONObject("{\"r\":\"   \"}")), "r"));
  }

  @Test
  public void zeroAndFalseAreRealValues() throws Exception {
    assertTrue(NeoDeclarativeValidation.evaluate(
        rules("q", "{\"minimum\":0,\"required\":true}"), SAME, new JSONObject("{\"q\":0}"))
        .isEmpty());
    assertTrue(NeoDeclarativeValidation.evaluate(
        rules("b", "{\"required\":true}"), SAME, new JSONObject("{\"b\":false}")).isEmpty());
  }

  /**
   * An omitted required field is never refused here, on any method: a PATCH leaves it unchanged and
   * a POST may still have it filled by the server, whose create path checks it after resolution. A
   * field sent empty is refused.
   */
  @Test
  public void omittedRequiredFieldIsNotRefusedButAnEmptyOneIs() throws Exception {
    Map<String, JSONObject> r = rules("r", "{\"required\":true}");
    assertTrue(NeoDeclarativeValidation.evaluate(r, SAME, new JSONObject("{\"x\":1}"))
        .isEmpty());
    assertTrue(NeoDeclarativeValidation.evaluate(r, SAME, null).isEmpty());
    assertEquals("REQUIRED", code(NeoDeclarativeValidation.evaluate(r, SAME,
        new JSONObject("{\"r\":null}")), "r"));
    assertEquals("REQUIRED", code(NeoDeclarativeValidation.evaluate(r, SAME,
        new JSONObject("{\"r\":\"\"}")), "r"));
  }

  /** Sent under its API key and its DAL name, the same violation is reported once. */
  @Test
  public void bothSpellingsOfAFieldReportEachCodeOnce() throws Exception {
    Map<String, List<JSONObject>> e = NeoDeclarativeValidation.evaluate(
        rules("etgoEmail", "{\"format\":\"email\",\"maxLength\":5}"),
        k -> "etgoEmail".equals(k) ? "email" : k,
        new JSONObject("{\"etgoEmail\":\"bad-one\",\"email\":\"bad-two\"}"));
    List<JSONObject> violations = e.get("etgoEmail");
    assertEquals(violations.toString(), 2, violations.size());
    assertEquals("TOO_LONG", violations.get(0).optString("code"));
    assertEquals("INVALID_FORMAT", violations.get(1).optString("code"));
  }

  /**
   * A number or boolean for a length-only text field is measured as its text, not refused as a
   * type error: a postal code sent as a number was accepted before and still is when it fits.
   */
  @Test
  public void numberForALengthOnlyFieldIsMeasuredAsText() throws Exception {
    Map<String, JSONObject> r = rules("postal", "{\"maxLength\":5}");
    assertTrue(NeoDeclarativeValidation.evaluate(r, SAME, new JSONObject("{\"postal\":28001}"))
        .isEmpty());
    assertEquals("TOO_LONG", code(NeoDeclarativeValidation.evaluate(r, SAME,
        new JSONObject("{\"postal\":280011}")), "postal"));
    assertEquals("INVALID_TYPE", code(NeoDeclarativeValidation.evaluate(r, SAME,
        new JSONObject("{\"postal\":{\"a\":1}}")), "postal"));
  }

  @Test
  public void dalPropertyNameAndDataWrapperAreChecked() throws Exception {
    Map<String, List<JSONObject>> e = NeoDeclarativeValidation.evaluate(
        rules("etgoEmail", "{\"format\":\"email\"}"),
        k -> "etgoEmail".equals(k) ? "email" : k, new JSONObject("{\"data\":{\"email\":\"bad\"}}"));
    assertEquals("INVALID_FORMAT", code(e, "etgoEmail"));
  }

  @Test
  public void unknownFormatIsNotEnforced() throws Exception {
    assertTrue(NeoDeclarativeValidation.evaluate(rules("x", "{\"format\":\"v9-new\"}"), SAME,
        new JSONObject("{\"x\":\"anything\"}")).isEmpty());
  }

  @Test
  public void responseShapeIsStableAndLeaksNothing() throws Exception {
    Map<String, List<JSONObject>> e = NeoDeclarativeValidation.evaluate(
        rules("etgoEmail", "{\"format\":\"email\"}"), SAME,
        new JSONObject("{\"etgoEmail\":\"secret@@\"}"));
    NeoResponse response = NeoDeclarativeValidation.toResponse(e);
    assertEquals(400, response.getHttpStatus());
    JSONObject error = response.getBody().getJSONObject("error");
    assertEquals("VALIDATION_FAILED", error.getString("code"));
    assertFalse(response.getBody().toString().contains("secret"));
    assertEquals("INVALID_FORMAT",
        error.getJSONObject("fields").getJSONArray("etgoEmail").getJSONObject(0).getString("code"));
  }

  @Test
  public void numericEnumComparesNumerically() throws Exception {
    Map<String, JSONObject> r = rules("n", "{\"enum\":[1,2]}");
    assertTrue(NeoDeclarativeValidation.evaluate(r, SAME, new JSONObject("{\"n\":1.0}"))
        .isEmpty());
    assertEquals("INVALID_ENUM", code(NeoDeclarativeValidation.evaluate(r, SAME,
        new JSONObject("{\"n\":3}")), "n"));
  }

  @Test
  public void unknownConstraintKeysAreIgnored() throws Exception {
    assertTrue(NeoDeclarativeValidation.evaluate(rules("x", "{\"pattern\":\"a+\",\"v\":2}"),
        SAME, new JSONObject("{\"x\":\"zzz\"}")).isEmpty());
  }

  @Test
  public void lengthCountsUtf16UnitsLikeTheContract() throws Exception {
    // U+1F600 is two UTF-16 units; the contract documents that semantics.
    assertEquals("TOO_LONG", code(NeoDeclarativeValidation.evaluate(rules("n", "{\"maxLength\":1}"),
        SAME, new JSONObject("{\"n\":\"\uD83D\uDE00\"}")), "n"));
  }

  // ---- refusalFor: the boundary NeoWritePreflight calls ----

  private static NeoContext context(String method, String body, SFEntity entity, Tab tab)
      throws Exception {
    return NeoContext.builder().specName("contacts").entityName("contact").httpMethod(method)
        .requestBody(new JSONObject(body)).adTab(tab).sfEntity(entity)
        .endpointType(NeoEndpointType.CRUD).build();
  }

  private Tab tab() {
    Table table = mock(Table.class);
    when(table.getName()).thenReturn("BusinessPartner");
    Tab tab = mock(Tab.class);
    when(tab.getTable()).thenReturn(table);
    return tab;
  }

  @Test
  public void refusalForWithoutRulesProceeds() throws Exception {
    SFEntity entity = mock(SFEntity.class);
    try (MockedStatic<McpFieldValidationRules> rules = mockStatic(McpFieldValidationRules.class)) {
      rules.when(() -> McpFieldValidationRules.forEntity(entity)).thenReturn(new LinkedHashMap<>());
      assertNull(NeoDeclarativeValidation.refusalFor(context("POST", "{}", entity, tab()), tab()));
    }
  }

  @Test
  public void refusalForViolationIsA400WithTheStableBody() throws Exception {
    SFEntity entity = mock(SFEntity.class);
    Tab tab = tab();
    NeoFieldFilter filter = mock(NeoFieldFilter.class);
    when(filter.resolveWritablePropName("etgoEmail")).thenReturn("email");
    try (MockedStatic<McpFieldValidationRules> rules = mockStatic(McpFieldValidationRules.class);
        MockedStatic<NeoFieldFilter> filters = mockStatic(NeoFieldFilter.class)) {
      rules.when(() -> McpFieldValidationRules.forEntity(entity))
          .thenReturn(rules("etgoEmail", "{\"format\":\"email\"}"));
      filters.when(() -> NeoFieldFilter.forEntity(entity, "BusinessPartner")).thenReturn(filter);

      NeoResponse post = NeoDeclarativeValidation.refusalFor(
          context("POST", "{\"etgoEmail\":\"top-secret\"}", entity, tab), tab);
      assertEquals(400, post.getHttpStatus());
      assertEquals("VALIDATION_FAILED", post.getBody().getJSONObject("error").getString("code"));
      assertFalse(post.getBody().toString().contains("top-secret"));

      // The DAL spelling of the same field is judged too, and a valid PATCH proceeds.
      assertEquals(400, NeoDeclarativeValidation.refusalFor(
          context("PATCH", "{\"email\":\"bad\"}", entity, tab), tab).getHttpStatus());
      assertNull(NeoDeclarativeValidation.refusalFor(
          context("PATCH", "{\"etgoEmail\":\"a@b.com\"}", entity, tab), tab));
    }
  }

  @Test
  public void relativeReferencesAreNotUrisOrUrls() throws Exception {
    for (String format : new String[] { "uri", "url" }) {
      Map<String, JSONObject> r = rules("w", "{\"format\":\"" + format + "\"}");
      assertEquals("INVALID_FORMAT", code(NeoDeclarativeValidation.evaluate(r, SAME,
          new JSONObject("{\"w\":\"foo/bar\"}")), "w"));
      assertTrue(NeoDeclarativeValidation.evaluate(r, SAME,
          new JSONObject("{\"w\":\"https://example.com/x\"}")).isEmpty());
    }
    // A URL needs a host; a bare URI scheme does not.
    assertEquals("INVALID_FORMAT", code(NeoDeclarativeValidation.evaluate(
        rules("w", "{\"format\":\"url\"}"), SAME, new JSONObject("{\"w\":\"mailto:a@b.com\"}")), "w"));
    assertTrue(NeoDeclarativeValidation.evaluate(rules("w", "{\"format\":\"uri\"}"), SAME,
        new JSONObject("{\"w\":\"mailto:a@b.com\"}")).isEmpty());
  }

  /** The refusal is logged with entity, field and code only: never the value. */
  @Test
  public void theRefusalLogHoldsFieldAndCodeButNotTheValue() throws Exception {
    SFEntity entity = mock(SFEntity.class);
    Tab tab = tab();
    NeoFieldFilter filter = mock(NeoFieldFilter.class);
    when(filter.resolveWritablePropName("etgoEmail")).thenReturn("etgoEmail");
    org.apache.logging.log4j.core.Logger logger = (org.apache.logging.log4j.core.Logger)
        org.apache.logging.log4j.LogManager.getLogger(NeoDeclarativeValidation.class);
    List<String> lines = new java.util.ArrayList<>();
    org.apache.logging.log4j.core.appender.AbstractAppender appender =
        new org.apache.logging.log4j.core.appender.AbstractAppender("cap", null, null, true,
            org.apache.logging.log4j.core.config.Property.EMPTY_ARRAY) {
          @Override
          public void append(org.apache.logging.log4j.core.LogEvent event) {
            lines.add(event.getMessage().getFormattedMessage());
          }
        };
    appender.start();
    logger.addAppender(appender);
    try (MockedStatic<McpFieldValidationRules> rules = mockStatic(McpFieldValidationRules.class);
        MockedStatic<NeoFieldFilter> filters = mockStatic(NeoFieldFilter.class)) {
      rules.when(() -> McpFieldValidationRules.forEntity(entity))
          .thenReturn(rules("etgoEmail", "{\"format\":\"email\"}"));
      filters.when(() -> NeoFieldFilter.forEntity(entity, "BusinessPartner")).thenReturn(filter);
      NeoDeclarativeValidation.refusalFor(
          context("POST", "{\"etgoEmail\":\"leak-me@@\"}", entity, tab), tab);
    } finally {
      logger.removeAppender(appender);
      appender.stop();
    }
    String log = String.join("\n", lines);
    assertTrue(log, log.contains("etgoEmail") && log.contains("INVALID_FORMAT"));
    assertFalse(log, log.contains("leak-me"));
    assertFalse(log, log.contains("Exception") || log.contains("SQL"));
  }
}
