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
import static org.junit.Assert.fail;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import javax.enterprise.inject.spi.BeanManager;

import org.codehaus.jettison.json.JSONObject;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.base.model.Entity;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.base.weld.WeldUtils;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Column;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.ui.Process;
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

  private static final String TAB_ID = "TTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTT";

  private static Process process(String id) {
    Process process = mock(Process.class);
    when(process.getId()).thenReturn(id);
    return process;
  }

  private static Column button(String dbName, Process process) {
    Column column = mock(Column.class);
    when(column.getDBColumnName()).thenReturn(dbName);
    when(column.getProcess()).thenReturn(process);
    return column;
  }

  /**
   * A draft document whose stored DocAction is CO, on a table with a DocAction button (docActionProc) and a non
   * DocAction button (otherProc), and a guard that refuses every CO. Returns the DB procedure answer.
   */
  private static NeoResponse runDbProcedure(Process docActionProc, Process otherProc, Process running,
      JSONObject params, NeoRecordProcessGuard guard) {
    Table table = mock(Table.class);
    when(table.getName()).thenReturn("Doc");
    List<Column> columns = List.of(button("DocAction", docActionProc), button("UpdateLines", otherProc),
        button("Description", null));
    when(table.getADColumnList()).thenReturn(columns);
    Tab tab = mock(Tab.class);
    when(tab.getTable()).thenReturn(table);
    Entity entity = mock(Entity.class);
    when(entity.hasProperty("documentAction")).thenReturn(true);
    BaseOBObject draft = mock(BaseOBObject.class);
    when(draft.getEntity()).thenReturn(entity);
    when(draft.get("documentAction")).thenReturn("CO");
    OBDal obDal = mock(OBDal.class);
    BeanManager beanManager = mock(BeanManager.class);
    when(obDal.get(Tab.class, TAB_ID)).thenReturn(tab);
    when(obDal.get("Doc", RECORD)).thenReturn(draft);
    try (MockedStatic<OBDal> dal = mockStatic(OBDal.class);
        MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<WeldUtils> weld = mockStatic(WeldUtils.class)) {
      dal.when(OBDal::getInstance).thenReturn(obDal);
      weld.when(WeldUtils::getStaticInstanceBeanManager).thenReturn(beanManager);
      weld.when(() -> WeldUtils.getInstances(NeoRecordProcessGuard.class)).thenReturn(List.of(guard));
      return NeoRecordProcessGuards.beforeDocAction(TAB_ID, RECORD, params, running);
    }
  }

  private static NeoRecordProcessGuard refusingEveryCompletion() {
    NeoRecordProcessGuard guard = refusing(REFUSAL);
    when(guard.isActive()).thenReturn(true);
    return guard;
  }

  @Test
  public void aNonDocActionProcedureOnADraftDocumentIsNotChecked() {
    // ETP-6693 review B1: UpdateLines / Calculate_Freight / Generatetemplate on a draft whose stored DocAction is CO.
    Process docActionProc = process("P_DOC");
    Process updateLines = process("P_UPD");
    NeoRecordProcessGuard guard = refusingEveryCompletion();

    assertNull(runDbProcedure(docActionProc, updateLines, updateLines, new JSONObject(), guard));
    verify(guard, never()).beforeDocAction(any(), any(), any());
  }

  @Test
  public void theDocActionProcedureIsCheckedOnTheStoredValueOrTheRequestedOne() throws Exception {
    Process docActionProc = process("P_DOC");
    Process updateLines = process("P_UPD");

    NeoResponse confirm = runDbProcedure(docActionProc, updateLines, docActionProc, new JSONObject(),
        refusingEveryCompletion());
    assertEquals(422, confirm.getHttpStatus());

    NeoResponse requested = runDbProcedure(docActionProc, updateLines, updateLines,
        new JSONObject().put("docAction", "CO"), refusingEveryCompletion());
    assertEquals(422, requested.getHttpStatus());
  }

  @Test
  public void aGuardThatFailsOnTheDbProcedurePathFailsTheProcess() {
    // ETP-6693 review W5: only the DocAction lookup may be swallowed, never the guard's own failure.
    Process docActionProc = process("P_DOC");
    NeoRecordProcessGuard failing = mock(NeoRecordProcessGuard.class);
    when(failing.isActive()).thenReturn(true);
    when(failing.beforeDocAction(any(), any(), any())).thenThrow(new IllegalStateException("flush failed"));

    try {
      runDbProcedure(docActionProc, process("P_UPD"), docActionProc, new JSONObject(), failing);
      fail("The guard's failure was swallowed and the procedure would run unchecked");
    } catch (IllegalStateException e) {
      assertEquals("flush failed", e.getMessage());
    }
  }

  @Test
  public void anInactiveGuardIsNeverAskedNorTheRecordRead() {
    Process docActionProc = process("P_DOC");
    NeoRecordProcessGuard off = refusing(REFUSAL);
    when(off.isActive()).thenReturn(false);

    assertNull(runDbProcedure(docActionProc, process("P_UPD"), docActionProc, new JSONObject(), off));
    verify(off, never()).beforeDocAction(any(), any(), any());
  }

  @Test
  public void onlyTheDocActionOrProcessingButtonIsTheDocActionProcess() {
    Process post = process("P_POST");
    Process other = process("P_OTHER");
    Table table = mock(Table.class);
    List<Column> columns = List.of(button("Processing", post), button("GenerateList", other));
    when(table.getADColumnList()).thenReturn(columns);
    Tab tab = mock(Tab.class);
    when(tab.getTable()).thenReturn(table);

    assertTrue(NeoRecordProcessGuards.isDocActionProcess(tab, post));
    assertFalse(NeoRecordProcessGuards.isDocActionProcess(tab, other));
    assertFalse(NeoRecordProcessGuards.isDocActionProcess(tab, null));
  }

  @Test
  public void aRefusalWithoutAFieldHasNone() throws Exception {
    NeoResponse response = NeoRecordProcessGuards.response(new NeoRecordProcessGuard.Refusal("K", "text", null));

    assertFalse(response.getBody().getJSONObject("error").has("field"));
  }
}
