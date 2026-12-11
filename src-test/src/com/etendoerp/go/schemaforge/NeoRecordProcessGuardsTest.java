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

package com.etendoerp.go.schemaforge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.codehaus.jettison.json.JSONObject;
import org.junit.Test;
import org.openbravo.model.ad.ui.Tab;

/**
 * How the CDI-discovered record-process guards (ETP-6693) are combined and answered: the first refusal wins and is
 * answered 422 {@code business_rule} in the envelope of a procedure's own refusal, with {@code error.field}; no
 * guard, or none refusing, lets the process run.
 *
 * @covers com.etendoerp.go.schemaforge.NeoRecordProcessGuards
 * @covers com.etendoerp.go.schemaforge.NeoRecordProcessGuard
 */
public class NeoRecordProcessGuardsTest {

  private static final Tab TAB = mock(Tab.class);
  private static final String RECORD = "RRRRRRRRRRRRRRRRRRRRRRRRRRRRRRRR";
  private static final NeoRecordProcessGuard.Refusal REFUSAL = new NeoRecordProcessGuard.Refusal(
      "ETGO_CustomFieldMandatoryMissing", "Fill in the mandatory custom fields before completing: Zone.", "DEF1");

  private static NeoRecordProcessGuard refusing(NeoRecordProcessGuard.Refusal refusal) {
    NeoRecordProcessGuard guard = mock(NeoRecordProcessGuard.class);
    when(guard.beforeDocAction(any(), any(), any())).thenReturn(refusal);
    return guard;
  }

  @Test
  public void theFirstRefusalWinsAndTheRestAreNotAsked() {
    NeoRecordProcessGuard declines = refusing(null);
    NeoRecordProcessGuard refuses = refusing(REFUSAL);
    NeoRecordProcessGuard never = refusing(new NeoRecordProcessGuard.Refusal("OTHER", "other", null));

    NeoResponse response = NeoRecordProcessGuards.first(List.of(declines, refuses, never),
        guard -> guard.beforeDocAction(TAB, RECORD, "CO"));

    assertEquals(422, response.getHttpStatus());
    verify(declines).beforeDocAction(TAB, RECORD, "CO");
    verify(never, never()).beforeDocAction(any(), any(), any());
  }

  @Test
  public void noGuardOrNoRefusalLetsTheProcessRun() {
    assertNull(NeoRecordProcessGuards.first(List.of(), guard -> guard.beforeDocAction(TAB, RECORD, "CO")));
    assertNull(NeoRecordProcessGuards.first(List.of(refusing(null)),
        guard -> guard.beforeDocAction(TAB, RECORD, "CO")));
  }

  @Test
  public void theDefaultMethodsDecline() {
    NeoRecordProcessGuard guard = new NeoRecordProcessGuard() {
    };
    assertNull(guard.beforeDocAction(TAB, RECORD, "CO"));
    assertNull(guard.beforeButton(TAB, RECORD, "Processing"));
  }

  @Test
  public void aRefusalIsABusinessRuleInTheProcedureEnvelopeWithTheField() throws Exception {
    NeoResponse response = NeoRecordProcessGuards.response(REFUSAL);

    assertEquals(422, response.getHttpStatus());
    JSONObject body = response.getBody();
    JSONObject error = body.getJSONObject("error");
    assertEquals("business_rule", error.getString("code"));
    assertEquals(REFUSAL.message(), error.getString("message"));
    assertEquals(REFUSAL.messageKey(), error.getJSONArray("messageKeys").getString(0));
    assertEquals("DEF1", error.getString("field"));
    assertEquals(REFUSAL.message(), body.getString(NeoProcessService.MESSAGE));
    assertEquals(REFUSAL.messageKey(), body.getJSONArray(NeoProcessService.MESSAGE_KEYS).getString(0));
  }

  @Test
  public void aRefusalWithoutAFieldHasNone() throws Exception {
    NeoResponse response = NeoRecordProcessGuards.response(new NeoRecordProcessGuard.Refusal("K", "text", null));

    assertFalse(response.getBody().getJSONObject("error").has("field"));
  }
}
