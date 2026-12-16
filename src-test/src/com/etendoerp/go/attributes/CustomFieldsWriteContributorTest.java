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
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;

import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.NeoWriteContribution;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * The custom-fields write contributor: which writes it claims and what it strips from the body, the refusals before
 * anything is written, and after the record write the version check and the values write.
 *
 * @covers com.etendoerp.go.attributes.CustomFieldsWriteContributor
 */
public class CustomFieldsWriteContributorTest {

  private static final String RECORD = "RRRRRRRRRRRRRRRRRRRRRRRRRRRRRRRR";
  private static final String DEFINITION = "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD";
  private static final NeoResponse WINDOW_NOT_ALLOWED = NeoResponse.error(422, "window not allowed");
  private static final NeoResponse FEATURE_DISABLED = NeoResponse.error(403, "feature disabled");
  private static final NeoResponse INVALID_REQUEST = NeoResponse.error(400, "invalid request");

  private final CustomFieldsWriteContributor contributor = new CustomFieldsWriteContributor();
  private final SFSpec spec = mock(SFSpec.class);

  private MockedStatic<CustomFieldTargets> targets;
  private MockedStatic<CustomFieldsFlag> flag;
  private MockedStatic<AttributeRecordValues> recordValues;
  private MockedStatic<CustomFieldValuesPayload> payload;

  @Before
  public void allowTheWrite() {
    targets = mockStatic(CustomFieldTargets.class);
    flag = mockStatic(CustomFieldsFlag.class);
    recordValues = mockStatic(AttributeRecordValues.class);
    payload = mockStatic(CustomFieldValuesPayload.class, CALLS_REAL_METHODS);
    targets.when(() -> CustomFieldTargets.isHeaderRequest(any())).thenReturn(true);
    targets.when(() -> CustomFieldTargets.windowNotAllowed(CustomFieldTargets.HTTP_UNPROCESSABLE))
        .thenReturn(WINDOW_NOT_ALLOWED);
    flag.when(CustomFieldsFlag::isEnabled).thenReturn(true);
    flag.when(CustomFieldsFlag::featureDisabled).thenReturn(FEATURE_DISABLED);
    recordValues.when(AttributeRecordValues::invalidRecordWrite).thenReturn(INVALID_REQUEST);
  }

  @After
  public void release() {
    targets.close();
    flag.close();
    recordValues.close();
    payload.close();
  }

  private NeoContext context(JSONObject body, boolean attrValues) {
    Map<String, String> params = new HashMap<>();
    if (attrValues) {
      params.put(CustomFieldValuesPayload.REQUEST_PARAMETER, "true");
    }
    SFEntity entity = mock(SFEntity.class);
    when(entity.getETGOSFSpec()).thenReturn(spec);
    return NeoContext.builder().specName("sales-order").entityName("header").httpMethod("PATCH")
        .recordId(RECORD).requestBody(body).queryParams(params).sfEntity(entity).build();
  }

  private static JSONObject values() throws Exception {
    return new JSONObject().put(DEFINITION, "red");
  }

  // --- claim ----------------------------------------------------------------------------------------

  @Test
  public void aWriteWithoutCustomFieldsIsDeclinedAndItsBodyUntouched() throws Exception {
    JSONObject body = new JSONObject().put("description", "x");

    assertNull(contributor.claim(context(body, false)));
    assertEquals("{\"description\":\"x\"}", body.toString());
  }

  @Test
  public void theClaimStripsTheValuesAndTheVersionFromTheBody() throws Exception {
    JSONObject body = new JSONObject().put("description", "x")
        .put(CustomFieldValuesPayload.FIELD_VALUES, values())
        .put(CustomFieldValuesPayload.FIELD_VERSION, "v1");

    NeoWriteContribution contribution = contributor.claim(context(body, false));

    assertNotNull(contribution);
    assertTrue(contribution.needsTransaction());
    assertFalse(body.has(CustomFieldValuesPayload.FIELD_VALUES));
    assertFalse(body.has(CustomFieldValuesPayload.FIELD_VERSION));
    assertEquals("x", body.getString("description"));
  }

  @Test
  public void aVersionAloneNeedsTheTransaction() throws Exception {
    JSONObject body = new JSONObject().put(CustomFieldValuesPayload.FIELD_VERSION, "v1");

    assertTrue(contributor.claim(context(body, false)).needsTransaction());
  }

  @Test
  public void anEnrichmentAloneIsClaimedWithoutATransactionNorAnyCheck() throws Exception {
    NeoContext context = context(new JSONObject().put("description", "x"), true);

    NeoWriteContribution contribution = contributor.claim(context);

    assertNotNull(contribution);
    assertFalse(contribution.needsTransaction());
    assertNull(contribution.beforeWrite(context));
    targets.verifyNoInteractions();
    flag.verifyNoInteractions();
  }

  /**
   * The public API sends the version on every write of a window that opts in, with or without values. On a window
   * with no active definition that version cannot change, so a write without values is left to core's own
   * transaction, exactly like a write without custom fields.
   */
  @Test
  public void aVersionAloneOnAWindowWithoutDefinitionsLeavesTheTransactionToCore() throws Exception {
    payload.when(() -> CustomFieldValuesPayload.matchesWindowWithoutDefinitions(spec, "empty")).thenReturn(true);
    NeoContext context = context(new JSONObject().put(CustomFieldValuesPayload.FIELD_VERSION, "empty"), false);
    NeoWriteContribution contribution = contributor.claim(context);

    assertNull(contribution.beforeWrite(context));

    assertFalse(contribution.needsTransaction());
    assertNull(contribution.afterWrite(context, RECORD));
    payload.verify(() -> CustomFieldValuesPayload.currentVersion(any(), any()), never());
  }

  @Test
  public void aVersionAloneOnAWindowWithDefinitionsKeepsTheTransactionAndTheCheck() throws Exception {
    payload.when(() -> CustomFieldValuesPayload.matchesWindowWithoutDefinitions(spec, "stale")).thenReturn(false);
    payload.when(() -> CustomFieldValuesPayload.currentVersion(spec, RECORD)).thenReturn("current");
    NeoContext context = context(new JSONObject().put(CustomFieldValuesPayload.FIELD_VERSION, "stale"), false);
    NeoWriteContribution contribution = contributor.claim(context);

    assertNull(contribution.beforeWrite(context));

    assertTrue(contribution.needsTransaction());
    assertEquals(409, contribution.afterWrite(context, RECORD).getHttpStatus());
  }

  @Test
  public void valuesWithAVersionAlwaysKeepTheTransaction() throws Exception {
    NeoContext context = context(new JSONObject().put(CustomFieldValuesPayload.FIELD_VALUES, values())
        .put(CustomFieldValuesPayload.FIELD_VERSION, "empty"), false);
    NeoWriteContribution contribution = contributor.claim(context);

    assertNull(contribution.beforeWrite(context));

    assertTrue(contribution.needsTransaction());
    payload.verify(() -> CustomFieldValuesPayload.matchesWindowWithoutDefinitions(any(), any()), never());
  }

  // --- beforeWrite ------------------------------------------------------------------------------------

  private NeoResponse beforeWrite(Object values) throws Exception {
    NeoContext context = context(new JSONObject().put(CustomFieldValuesPayload.FIELD_VALUES, values), false);
    return contributor.claim(context).beforeWrite(context);
  }

  @Test
  public void anotherEntityOrWindowIsRefused422() throws Exception {
    targets.when(() -> CustomFieldTargets.isHeaderRequest(any())).thenReturn(false);

    assertSame(WINDOW_NOT_ALLOWED, beforeWrite(values()));
    targets.verify(() -> CustomFieldTargets.windowNotAllowed(CustomFieldTargets.HTTP_UNPROCESSABLE));
  }

  @Test
  public void theFlagOffIsRefused403() throws Exception {
    flag.when(CustomFieldsFlag::isEnabled).thenReturn(false);

    assertSame(FEATURE_DISABLED, beforeWrite(values()));
  }

  @Test
  public void valuesThatAreNotAnObjectAreRefused400() throws Exception {
    for (Object notAnObject : new Object[] { "red", new JSONArray().put("red"), JSONObject.NULL, 7 }) {
      assertSame(String.valueOf(notAnObject), INVALID_REQUEST, beforeWrite(notAnObject));
    }
  }

  @Test
  public void anObjectOfValuesOnAnAllowedWindowGoesOn() throws Exception {
    assertNull(beforeWrite(values()));
  }

  // --- afterWrite --------------------------------------------------------------------------------------

  @Test
  public void aStaleVersionAnswers409AndWritesNoValue() throws Exception {
    payload.when(() -> CustomFieldValuesPayload.currentVersion(spec, RECORD)).thenReturn("current");
    NeoContext context = context(new JSONObject().put(CustomFieldValuesPayload.FIELD_VALUES, values())
        .put(CustomFieldValuesPayload.FIELD_VERSION, "stale"), false);

    NeoResponse refusal = contributor.claim(context).afterWrite(context, RECORD);

    assertEquals(409, refusal.getHttpStatus());
    assertEquals("stale_record", refusal.getBody().getString("error"));
    recordValues.verify(() -> AttributeRecordValues.write(any()), never());
  }

  @Test
  public void aCurrentVersionWritesTheValuesOfTheRecord() throws Exception {
    payload.when(() -> CustomFieldValuesPayload.currentVersion(spec, RECORD)).thenReturn("current");
    AtomicReference<JSONObject> sent = new AtomicReference<>();
    recordValues.when(() -> AttributeRecordValues.write(any())).thenAnswer(inv -> {
      sent.set(inv.getArgument(0));
      return NeoResponse.ok(new JSONObject());
    });
    NeoContext context = context(new JSONObject().put(CustomFieldValuesPayload.FIELD_VALUES, values())
        .put(CustomFieldValuesPayload.FIELD_VERSION, "current"), false);

    assertNull(contributor.claim(context).afterWrite(context, RECORD));
    assertEquals("sales-order", sent.get().getString(AttributeRecordValues.SPEC_PARAM));
    assertEquals(RECORD, sent.get().getString(AttributeRecordValues.RECORD_ID));
    assertEquals("red", sent.get().getJSONObject(AttributeRecordValues.VALUES).getString(DEFINITION));
  }

  @Test
  public void aRefusalOfTheValuesWriteIsPassedThrough() throws Exception {
    NeoResponse refused = NeoResponse.error(422, "custom_field_unknown");
    recordValues.when(() -> AttributeRecordValues.write(any())).thenReturn(refused);
    NeoContext context = context(new JSONObject().put(CustomFieldValuesPayload.FIELD_VALUES, values()), false);

    assertSame(refused, contributor.claim(context).afterWrite(context, RECORD));
    payload.verify(() -> CustomFieldValuesPayload.currentVersion(any(), any()), never());
  }

  @Test
  public void aMatchingVersionWithoutValuesWritesNothing() throws Exception {
    payload.when(() -> CustomFieldValuesPayload.currentVersion(spec, RECORD)).thenReturn("current");
    NeoContext context = context(new JSONObject().put(CustomFieldValuesPayload.FIELD_VERSION, "current"), false);

    assertNull(contributor.claim(context).afterWrite(context, RECORD));
    recordValues.verify(() -> AttributeRecordValues.write(any()), never());
  }

  // --- enrich -----------------------------------------------------------------------------------------

  @Test
  public void theResponseIsEnrichedOnlyWhenAsked() throws Exception {
    NeoResponse written = NeoResponse.ok(new JSONObject());
    NeoResponse enriched = NeoResponse.ok(new JSONObject());
    NeoContext asked = context(new JSONObject().put(CustomFieldValuesPayload.FIELD_VALUES, values()), true);
    NeoContext notAsked = context(new JSONObject().put(CustomFieldValuesPayload.FIELD_VALUES, values()), false);
    payload.when(() -> CustomFieldValuesPayload.attach(asked, written)).thenReturn(enriched);

    assertSame(enriched, contributor.claim(asked).enrich(asked, written));
    assertSame(written, contributor.claim(notAsked).enrich(notAsked, written));
  }
}
