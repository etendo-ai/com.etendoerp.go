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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.codehaus.jettison.json.JSONObject;
import org.hibernate.Session;
import org.hibernate.exception.GenericJDBCException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.openbravo.base.model.Entity;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.base.weld.WeldUtils;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.service.json.DataToJsonConverter;
import org.openbravo.service.json.JsonConstants;
import org.openbravo.service.json.JsonToDataConverter;
import org.openbravo.service.json.JsonUtils;

import com.etendoerp.go.mcp.LogCapture;

/**
 * Unit tests for NEO's write service: it persists like core's — committing a single write, leaving
 * a batch's transaction to the batch — and keeps the exception of a failed write so the failure is
 * classified by what it is (ETP-5782).
 *
 * @covers com.etendoerp.go.schemaforge.NeoBatchJsonDataService
 */
class NeoBatchJsonDataServiceTest {

  private static final String CORE_FAILURE =
      "{\"response\":{\"status\":-1,\"error\":{\"message\":\"m\"}}}";

  /** Core's pre/post actions run the injected extensions, which do not exist outside Etendo. */
  private static class TestableService extends NeoBatchJsonDataService {
    @Override
    protected String doPreAction(Map<String, String> parameters, String content,
        DataSourceAction action) {
      return content;
    }

    @Override
    protected String doPostAction(Map<String, String> parameters, String content,
        DataSourceAction action, String originalObject) {
      return content;
    }
  }

  private TestableService service;
  private OBDal dal;
  private OBProvider provider;
  private BaseOBObject bob;
  private JsonToDataConverter fromJson;

  @BeforeEach
  void setUp() throws Exception {
    // DefaultJsonDataService's static initialiser asks Weld for its singleton.
    try (MockedStatic<WeldUtils> weld = mockStatic(WeldUtils.class)) {
      service = spy(new TestableService());
    }
    dal = mock(OBDal.class);
    when(dal.getSession()).thenReturn(mock(Session.class));
    provider = mock(OBProvider.class);
    bob = mock(BaseOBObject.class);
    Entity entity = mock(Entity.class);
    when(bob.getEntity()).thenReturn(entity);
    when(bob.getEntityName()).thenReturn("Order");
    when(bob.getId()).thenReturn("A");
    when(dal.get("Order", "A")).thenReturn(bob);
    DataToJsonConverter toJson = mock(DataToJsonConverter.class);
    when(toJson.toJsonObjects(any())).thenReturn(List.of(new JSONObject().put("id", "A")));
    when(provider.get(DataToJsonConverter.class)).thenReturn(toJson);
    fromJson = mock(JsonToDataConverter.class);
    when(fromJson.toBaseOBObject(any())).thenReturn(bob);
    when(provider.get(JsonToDataConverter.class)).thenReturn(fromJson);
  }

  private Map<String, String> params() {
    Map<String, String> params = new HashMap<>();
    params.put(JsonConstants.ENTITYNAME, "Order");
    params.put(JsonConstants.ID, "A");
    return params;
  }

  @Test
  @DisplayName("a single write commits, as core does")
  void singleWriteCommits() {
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<OBDal> obdal = mockStatic(OBDal.class);
        MockedStatic<OBProvider> prov = mockStatic(OBProvider.class);
        MockedStatic<JsonUtils> json = mockStatic(JsonUtils.class)) {
      obdal.when(OBDal::getInstance).thenReturn(dal);
      prov.when(OBProvider::getInstance).thenReturn(provider);
      json.when(() -> JsonUtils.getAdditionalProperties(any())).thenReturn(Collections.emptyList());

      String result = service.update(params(), "{\"data\":{\"id\":\"A\"}}");

      assertNotNull(result);
      verify(dal).commitAndClose();
    }
  }

  @Test
  @DisplayName("a write inside a batch leaves the commit to the batch")
  void batchWriteDefersTheCommit() {
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<OBDal> obdal = mockStatic(OBDal.class);
        MockedStatic<OBProvider> prov = mockStatic(OBProvider.class);
        MockedStatic<JsonUtils> json = mockStatic(JsonUtils.class)) {
      obdal.when(OBDal::getInstance).thenReturn(dal);
      prov.when(OBProvider::getInstance).thenReturn(provider);
      json.when(() -> JsonUtils.getAdditionalProperties(any())).thenReturn(Collections.emptyList());
      BatchService.beginCallerOwnedTransaction();
      try {
        service.update(params(), "{\"data\":{\"id\":\"A\"}}");
      } finally {
        BatchService.endCallerOwnedTransaction();
      }

      verify(dal, never()).commitAndClose();
    }
  }

  @Test
  @DisplayName("a single conversion refusal rolls back without saving or committing")
  void singleConversionRefusalRollsBack() throws Exception {
    assertConversionRefusal(false);
    verify(dal).rollbackAndClose();
  }

  @Test
  @DisplayName("a batch conversion refusal leaves rollback to the transaction owner")
  void batchConversionRefusalLeavesRollbackToTheCaller() throws Exception {
    assertConversionRefusal(true);
    verify(dal, never()).rollbackAndClose();
  }

  private void assertConversionRefusal(boolean callerOwnsTransaction) throws Exception {
    when(fromJson.hasErrors()).thenReturn(true);
    when(fromJson.getErrors()).thenReturn(Collections.emptyList());
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<OBDal> obdal = mockStatic(OBDal.class);
        MockedStatic<OBProvider> prov = mockStatic(OBProvider.class)) {
      obdal.when(OBDal::getInstance).thenReturn(dal);
      prov.when(OBProvider::getInstance).thenReturn(provider);
      if (callerOwnsTransaction) {
        BatchService.beginCallerOwnedTransaction();
      }
      try {
        JSONObject result = new JSONObject(service.update(params(), "{\"data\":{\"id\":\"A\"}}"));
        JSONObject response = result.getJSONObject(JsonConstants.RESPONSE_RESPONSE);
        assertEquals(JsonConstants.RPCREQUEST_STATUS_VALIDATION_ERROR,
            response.getInt(JsonConstants.RESPONSE_STATUS));
        assertEquals(0, response.getJSONObject(JsonConstants.RESPONSE_ERRORS).length());
        verify(dal, never()).save(any());
        verify(dal, never()).commitAndClose();
        verify(service, never()).doPostAction(any(), anyString(), any(), anyString());
      } finally {
        if (callerOwnsTransaction) {
          BatchService.endCallerOwnedTransaction();
        }
      }
    }
  }

  @Test
  @DisplayName("the single-write post action finishes before the transaction is committed")
  void singleWriteRunsPostActionBeforeCommitting() throws Exception {
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<OBDal> obdal = mockStatic(OBDal.class);
        MockedStatic<OBProvider> prov = mockStatic(OBProvider.class);
        MockedStatic<JsonUtils> json = mockStatic(JsonUtils.class)) {
      obdal.when(OBDal::getInstance).thenReturn(dal);
      prov.when(OBProvider::getInstance).thenReturn(provider);
      json.when(() -> JsonUtils.getAdditionalProperties(any())).thenReturn(Collections.emptyList());
      Map<String, String> parameters = params();
      String content = "{\"data\":{\"id\":\"A\"}}";

      JSONObject result = new JSONObject(service.update(parameters, content));

      assertEquals(JsonConstants.RPCREQUEST_STATUS_SUCCESS,
          result.getJSONObject(JsonConstants.RESPONSE_RESPONSE).getInt(JsonConstants.RESPONSE_STATUS));
      InOrder order = inOrder(service, dal);
      order.verify(service).doPostAction(eq(parameters), anyString(),
          eq(NeoBatchJsonDataService.DataSourceAction.UPDATE), eq(content));
      order.verify(dal).commitAndClose();
      verify(dal, never()).rollbackAndClose();
    }
  }

  @Test
  @DisplayName("a delete refused because the row is still referenced is classified 409 record_in_use")
  void deleteOfAReferencedRowIsRecordInUse() throws Exception {
    // Core's delete commits the response first, then removes in a transaction of its own.
    doThrow(new GenericJDBCException("could not execute statement",
        new SQLException("ERROR: is still referenced from table \"c_orderline\"", "23503")))
        .when(dal).remove(bob);
    try (MockedStatic<OBDal> obdal = mockStatic(OBDal.class);
        MockedStatic<OBProvider> prov = mockStatic(OBProvider.class);
        MockedStatic<JsonUtils> json = mockStatic(JsonUtils.class)) {
      obdal.when(OBDal::getInstance).thenReturn(dal);
      prov.when(OBProvider::getInstance).thenReturn(provider);
      json.when(() -> JsonUtils.convertExceptionToJson(any())).thenReturn(CORE_FAILURE);

      JSONObject result = new JSONObject(service.remove(params()));

      JSONObject classification = NeoErrorResponses.classificationOf(
          result.getJSONObject(JsonConstants.RESPONSE_RESPONSE));
      assertNotNull(classification);
      assertEquals(409, classification.getInt("status"));
      assertEquals(NeoErrorClassifier.CODE_RECORD_IN_USE, classification.getString("code"));
      verify(dal, times(1)).commitAndClose();
    }
  }

  @Test
  @DisplayName("a delete inside a batch flushes into the batch's transaction instead of committing")
  void batchDeleteJoinsTheCallerTransaction() throws Exception {
    Session session = mock(Session.class);
    when(dal.getSession()).thenReturn(session);
    try (MockedStatic<OBDal> obdal = mockStatic(OBDal.class);
        MockedStatic<OBProvider> prov = mockStatic(OBProvider.class)) {
      obdal.when(OBDal::getInstance).thenReturn(dal);
      prov.when(OBProvider::getInstance).thenReturn(provider);
      BatchService.beginCallerOwnedTransaction();
      try {
        JSONObject result = new JSONObject(service.remove(params()));

        assertEquals(JsonConstants.RPCREQUEST_STATUS_SUCCESS, result
            .getJSONObject(JsonConstants.RESPONSE_RESPONSE).getInt(JsonConstants.RESPONSE_STATUS));
      } finally {
        BatchService.endCallerOwnedTransaction();
      }
      verify(dal, never()).commitAndClose();
      InOrder order = inOrder(dal, session);
      order.verify(dal).flush();
      order.verify(session).clear();
      order.verify(dal).remove(bob);
      order.verify(dal).flush();
    }
  }

  @Test
  @DisplayName("a referenced row deleted inside a batch is refused 409 by its own operation")
  void batchDeleteOfAReferencedRowIsRecordInUse() throws Exception {
    // The FK check fires when the delete is flushed, the second flush of the operation.
    doNothing().doThrow(new GenericJDBCException("could not execute statement",
        new SQLException("ERROR: is still referenced from table \"c_orderline\"", "23503")))
        .when(dal).flush();
    try (MockedStatic<OBDal> obdal = mockStatic(OBDal.class);
        MockedStatic<OBProvider> prov = mockStatic(OBProvider.class);
        MockedStatic<JsonUtils> json = mockStatic(JsonUtils.class)) {
      obdal.when(OBDal::getInstance).thenReturn(dal);
      prov.when(OBProvider::getInstance).thenReturn(provider);
      json.when(() -> JsonUtils.convertExceptionToJson(any())).thenReturn(CORE_FAILURE);
      BatchService.beginCallerOwnedTransaction();
      JSONObject result;
      try {
        result = new JSONObject(service.remove(params()));
      } finally {
        BatchService.endCallerOwnedTransaction();
      }

      JSONObject classification = NeoErrorResponses.classificationOf(
          result.getJSONObject(JsonConstants.RESPONSE_RESPONSE));
      assertNotNull(classification);
      assertEquals(409, classification.getInt("status"));
      assertEquals(NeoErrorClassifier.CODE_RECORD_IN_USE, classification.getString("code"));
      verify(dal, never()).commitAndClose();
    }
  }

  @Test
  @DisplayName("a deferred trigger refusing the commit of a single write is still classified")
  void commitTimeRefusalIsClassified() throws Exception {
    doThrow(new GenericJDBCException("could not commit",
        new SQLException("ERROR: @20502@", "P0001"))).when(dal).commitAndClose();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<OBDal> obdal = mockStatic(OBDal.class);
        MockedStatic<OBProvider> prov = mockStatic(OBProvider.class);
        MockedStatic<JsonUtils> json = mockStatic(JsonUtils.class);
        MockedStatic<org.openbravo.erpCommon.utility.OBMessageUtils> msg =
            mockStatic(org.openbravo.erpCommon.utility.OBMessageUtils.class)) {
      obdal.when(OBDal::getInstance).thenReturn(dal);
      prov.when(OBProvider::getInstance).thenReturn(provider);
      json.when(() -> JsonUtils.getAdditionalProperties(any())).thenReturn(Collections.emptyList());
      json.when(() -> JsonUtils.convertExceptionToJson(any())).thenReturn(CORE_FAILURE);
      msg.when(() -> org.openbravo.erpCommon.utility.OBMessageUtils.translateError(any(), any(),
          any(), anyString())).thenReturn(new org.openbravo.erpCommon.utility.OBError());

      JSONObject result = new JSONObject(service.update(params(), "{\"data\":{\"id\":\"A\"}}"));

      JSONObject classification = NeoErrorResponses.classificationOf(
          result.getJSONObject(JsonConstants.RESPONSE_RESPONSE));
      assertEquals(NeoErrorClassifier.CODE_BUSINESS_RULE, classification.getString("code"));
    }
  }

  /**
   * ETP-6247: a row the save itself removed (the etabam observer orphan-deleted a contact's bank
   * account through its partner's bag) is no longer in the database when the write re-reads it.
   * Core dereferenced the missing object and failed with a NullPointerException, answered as an
   * unexplained 500; it is now a keyed 422 worded from the catalog, answered through the same
   * failure path (and so the same rollback) as any other failed write, without committing.
   */
  @Test
  @DisplayName("a saved row the save removed is a keyed refusal, not a NullPointerException")
  void savedRowRemovedBySaveIsAKeyedRefusal() throws Exception {
    when(dal.get("Order", "A")).thenReturn(null);
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<OBDal> obdal = mockStatic(OBDal.class);
        MockedStatic<OBProvider> prov = mockStatic(OBProvider.class);
        MockedStatic<JsonUtils> json = mockStatic(JsonUtils.class);
        MockedStatic<org.openbravo.erpCommon.utility.OBMessageUtils> msg =
            mockStatic(org.openbravo.erpCommon.utility.OBMessageUtils.class)) {
      obdal.when(OBDal::getInstance).thenReturn(dal);
      prov.when(OBProvider::getInstance).thenReturn(provider);
      json.when(() -> JsonUtils.getAdditionalProperties(any())).thenReturn(Collections.emptyList());
      json.when(() -> JsonUtils.convertExceptionToJson(any())).thenReturn(CORE_FAILURE);
      msg.when(() -> org.openbravo.erpCommon.utility.OBMessageUtils.translateError(any(), any(),
          any(), anyString())).thenReturn(new org.openbravo.erpCommon.utility.OBError());

      JSONObject result = new JSONObject(service.update(params(), "{\"data\":{\"id\":\"A\"}}"));

      JSONObject classification = NeoErrorResponses.classificationOf(
          result.getJSONObject(JsonConstants.RESPONSE_RESPONSE));
      assertNotNull(classification);
      assertEquals(422, classification.getInt("status"));
      assertEquals(NeoErrorClassifier.CODE_BUSINESS_RULE, classification.getString("code"));
      assertEquals(NeoBatchJsonDataService.MSG_RECORD_REMOVED_ON_SAVE,
          classification.getJSONArray("messageKeys").getString(0));
      // No request language in a unit test: the English catalog words it, never the generic text.
      assertEquals("The record could not be saved: a system process removed it while saving it.",
          classification.getString("message"));
      verify(dal, never()).commitAndClose();
      verify(service, never()).doPostAction(any(), anyString(), any(), anyString());
    }
  }

  @Test
  @DisplayName("a saved row the save removed inside a batch is the same keyed refusal, not committed")
  void savedRowRemovedInsideABatchIsAKeyedRefusal() throws Exception {
    when(dal.get("Order", "A")).thenReturn(null);
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<OBDal> obdal = mockStatic(OBDal.class);
        MockedStatic<OBProvider> prov = mockStatic(OBProvider.class);
        MockedStatic<JsonUtils> json = mockStatic(JsonUtils.class);
        MockedStatic<org.openbravo.erpCommon.utility.OBMessageUtils> msg =
            mockStatic(org.openbravo.erpCommon.utility.OBMessageUtils.class)) {
      obdal.when(OBDal::getInstance).thenReturn(dal);
      prov.when(OBProvider::getInstance).thenReturn(provider);
      json.when(() -> JsonUtils.convertExceptionToJson(any())).thenReturn(CORE_FAILURE);
      msg.when(() -> org.openbravo.erpCommon.utility.OBMessageUtils.translateError(any(), any(),
          any(), anyString())).thenReturn(new org.openbravo.erpCommon.utility.OBError());
      BatchService.beginCallerOwnedTransaction();
      JSONObject result;
      try {
        result = new JSONObject(service.update(params(), "{\"data\":{\"id\":\"A\"}}"));
      } finally {
        BatchService.endCallerOwnedTransaction();
      }

      JSONObject classification = NeoErrorResponses.classificationOf(
          result.getJSONObject(JsonConstants.RESPONSE_RESPONSE));
      assertEquals(422, classification.getInt("status"));
      assertEquals(NeoBatchJsonDataService.MSG_RECORD_REMOVED_ON_SAVE,
          classification.getJSONArray("messageKeys").getString(0));
      verify(dal, never()).commitAndClose();
    }
  }

  private Map<String, String> paramsWithTabAndWindow() {
    Map<String, String> params = params();
    params.put(JsonConstants.TAB_PARAMETER, "186");
    params.put(JsonConstants.WINDOW_ID, "143");
    return params;
  }

  @Test
  @DisplayName("a failed update logs the entity, tab, window and record it was writing")
  void failedUpdateLogsItsWriteContext() throws Exception {
    when(fromJson.toBaseOBObject(any())).thenThrow(new NullPointerException("boom"));
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<OBDal> obdal = mockStatic(OBDal.class);
        MockedStatic<OBProvider> prov = mockStatic(OBProvider.class);
        MockedStatic<JsonUtils> json = mockStatic(JsonUtils.class);
        LogCapture capture = new LogCapture(NeoErrorResponses.class)) {
      obdal.when(OBDal::getInstance).thenReturn(dal);
      prov.when(OBProvider::getInstance).thenReturn(provider);
      json.when(() -> JsonUtils.convertExceptionToJson(any())).thenReturn(CORE_FAILURE);

      service.update(paramsWithTabAndWindow(), "{\"data\":{\"id\":\"A\"}}");

      String message = capture.events().get(0).getMessage().getFormattedMessage();
      assertTrue(message.startsWith("Write failed: 500 server_error"), message);
      assertTrue(message.contains("operation=PUT entity=Order tab=186 window=143 record=A"),
          message);
    }
  }

  @Test
  @DisplayName("a failed delete logs the entity, tab, window and record it was removing")
  void failedDeleteLogsItsWriteContext() throws Exception {
    doThrow(new NullPointerException("boom")).when(dal).remove(bob);
    try (MockedStatic<OBDal> obdal = mockStatic(OBDal.class);
        MockedStatic<OBProvider> prov = mockStatic(OBProvider.class);
        MockedStatic<JsonUtils> json = mockStatic(JsonUtils.class);
        LogCapture capture = new LogCapture(NeoErrorResponses.class)) {
      obdal.when(OBDal::getInstance).thenReturn(dal);
      prov.when(OBProvider::getInstance).thenReturn(provider);
      json.when(() -> JsonUtils.convertExceptionToJson(any())).thenReturn(CORE_FAILURE);

      service.remove(paramsWithTabAndWindow());

      String message = capture.events().get(0).getMessage().getFormattedMessage();
      assertTrue(message.contains("operation=DELETE entity=Order tab=186 window=143 record=A"),
          message);
    }
  }

  @Test
  @DisplayName("giving up on a dirty session does not put the request body in the exception")
  void flushGiveUpMessageCarriesNoRequestContent() throws Exception {
    when(dal.isSessionDirty()).thenReturn(true);
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<OBDal> obdal = mockStatic(OBDal.class);
        MockedStatic<OBProvider> prov = mockStatic(OBProvider.class);
        MockedStatic<JsonUtils> json = mockStatic(JsonUtils.class);
        LogCapture capture = new LogCapture(NeoErrorResponses.class)) {
      obdal.when(OBDal::getInstance).thenReturn(dal);
      prov.when(OBProvider::getInstance).thenReturn(provider);
      json.when(() -> JsonUtils.convertExceptionToJson(any())).thenReturn(CORE_FAILURE);
      json.when(() -> JsonUtils.getAdditionalProperties(any()))
          .thenReturn(Collections.emptyList());

      service.update(params(), "{\"data\":{\"id\":\"A\",\"taxID\":\"B12345678\"}}");

      Throwable thrown = capture.events().get(0).getThrown();
      assertNotNull(thrown);
      assertTrue(thrown.getMessage().contains("Infinite loop in flushing"));
      assertFalse(capture.everything().contains("B12345678"));
      assertFalse(thrown.getMessage().contains("taxID"));
    }
  }
}
