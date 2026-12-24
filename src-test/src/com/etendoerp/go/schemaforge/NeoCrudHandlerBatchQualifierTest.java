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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Column;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.domain.Reference;
import org.openbravo.model.ad.ui.Tab;
import org.openbravo.service.json.DefaultJsonDataService;

import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFSpec;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.go.schemaforge.util.NeoAccountingAccessPolicy;
import com.etendoerp.go.schemaforge.util.NeoCrudHelper;
import com.etendoerp.go.schemaforge.util.NeoExtensionIndex;
import com.etendoerp.go.schemaforge.util.NeoTypeCoercionHelper;

/**
 * ETP-6481 — also guards {@code NeoHandler#completeFilteredWrite}: the default create and update
 * steps call it, after {@code injectCommercialAmounts}, on the body that is saved, and also on the
 * servlet-less batch path.
 *
 * <p>ETP-5184 — regression guard for the {@code etendo_batch} NPE on entities carrying a
 * {@code Java_Qualifier}.
 *
 * <p><b>Defect guarded.</b> {@code executePostCreate} resolved the entity's {@link NeoHandler}
 * through {@code servlet.lookupHandler(javaQualifier)}. That call sits in the DEFAULT create path,
 * which {@link BatchService#forBatchOnly()} is documented to reach with a {@code null} servlet
 * ("only {@code handleWithHooks} touches the owning servlet"). So every {@code etendo_batch} create on
 * an entity with a non-blank {@code Java_Qualifier} died with an NPE on {@code this.servlet} and
 * rolled the whole batch back. The fix resolves the handler through the static
 * {@code NeoServletSupport.lookupHandler} instead.</p>
 *
 * <p><b>How far these tests drive the create.</b> {@code DefaultJsonDataService} cannot be mocked
 * in a unit test — its static initializer needs a Weld/CDI context (the same limitation
 * {@code NeoCrudHelperTest} records). So {@code executePostCreate} is invoked with a {@code null}
 * service and runs the whole pipeline up to, and only up to, the DAL write. That is past the
 * handler lookup, which is what matters here: the create either reaches the write (fix present) or
 * dies earlier on {@code this.servlet} (defect present), and
 * {@link #createWithQualifierFailsOnlyAtTheDalWriteNotOnTheServlet()} tells those two apart by
 * name.</p>
 *
 * <p>ETP-6822 — the contacts billing strip no longer lives in this class: a create through REST
 * single and through {@code /batch} saves what the real {@code BusinessPartnerHandler} leaves.</p>
 *
 * @covers com.etendoerp.go.schemaforge.NeoCrudHandler
 * @covers com.etendoerp.go.schemaforge.NeoMandatoryFieldValidator
 * @covers com.etendoerp.go.schemaforge.BatchService
 * @covers com.etendoerp.go.schemaforge.BusinessPartnerHandler
 */
class NeoCrudHandlerBatchQualifierTest {

  private static final String QUALIFIER = "internal-consumption-line";
  private static final String DAL_ENTITY = "OrderLine";
  private static final String HANDLER_PROTECTED_FIELD = "priceList";

  /** Fixture bundling the statics the create pipeline reaches past the handler lookup. */
  private static final class Pipeline implements AutoCloseable {
    final MockedStatic<NeoCrudHelper> crudHelper;
    final MockedStatic<NeoMandatoryDefaultsService> mandatoryDefaults;
    final MockedStatic<NeoServletSupport> servletSupport;
    final MockedStatic<NeoDefaultsCascadeHelper> cascade;
    final MockedStatic<DocTypeResolver> docType;
    final MockedStatic<NeoCommercialLinePolicy> linePolicy;
    final MockedStatic<NeoMandatoryFieldValidator> mandatoryValidator;
    final MockedStatic<NeoTypeCoercionHelper> coercion;
    final MockedStatic<ModelProvider> modelProvider;

    Pipeline() {
      this(Mockito.RETURNS_DEFAULTS);
    }

    Pipeline(Answer<Object> servletSupportAnswer) {
      crudHelper = mockStatic(NeoCrudHelper.class);
      crudHelper.when(() -> NeoCrudHelper.snapshotBodyFields(any()))
          .thenReturn(new HashSet<>());
      crudHelper.when(() -> NeoCrudHelper.snapshotMandatoryBodyFields(any(), any()))
          .thenReturn(new HashSet<>());

      mandatoryDefaults = mockStatic(NeoMandatoryDefaultsService.class);
      servletSupport = mockStatic(NeoServletSupport.class, servletSupportAnswer);
      cascade = mockStatic(NeoDefaultsCascadeHelper.class);
      docType = mockStatic(DocTypeResolver.class);
      linePolicy = mockStatic(NeoCommercialLinePolicy.class);

      mandatoryValidator = mockStatic(NeoMandatoryFieldValidator.class);
      mandatoryValidator.when(() -> NeoMandatoryFieldValidator.findMissingMandatoryFields(any(),
          any(), any())).thenReturn(Collections.emptyList());

      coercion = mockStatic(NeoTypeCoercionHelper.class);
      coercion.when(() -> NeoTypeCoercionHelper.wrapForSmartclient(any(), anyString(), any()))
          .thenReturn("{\"data\":{}}");

      ModelProvider provider = mock(ModelProvider.class);
      modelProvider = mockStatic(ModelProvider.class);
      modelProvider.when(ModelProvider::getInstance).thenReturn(provider);
      when(provider.getEntity(anyString(), anyBoolean())).thenReturn(null);
    }

    @Override
    public void close() {
      // Reverse open order, as Mockito's scope nesting requires.
      modelProvider.close();
      coercion.close();
      mandatoryValidator.close();
      linePolicy.close();
      docType.close();
      cascade.close();
      servletSupport.close();
      mandatoryDefaults.close();
      crudHelper.close();
    }
  }

  private static NeoContext contextWithQualifier(Tab adTab, String qualifier, JSONObject body) {
    SFEntity sfEntity = mock(SFEntity.class);
    when(sfEntity.getJavaQualifier()).thenReturn(qualifier);
    return NeoContext.builder()
        .specName("sales-order")
        .entityName("orderLine")
        .httpMethod("POST")
        .requestBody(body)
        .queryParams(new HashMap<>())
        .adTab(adTab)
        .sfEntity(sfEntity)
        .obContext(mock(OBContext.class))
        .endpointType(NeoEndpointType.CRUD)
        .build();
  }

  private static NeoFieldFilter passThroughFilter(JSONObject body) {
    NeoFieldFilter filter = mock(NeoFieldFilter.class);
    when(filter.filterCreateRequest(any())).thenReturn(body);
    return filter;
  }

  private static NeoHandler handlerProtecting(String... fields) {
    NeoHandler handler = mock(NeoHandler.class);
    when(handler.protectedCreateCalloutFields(any())).thenReturn(Set.of(fields));
    return handler;
  }

  /**
   * Invokes the private {@code executePostCreate} with a {@code null} JSON service, so the create
   * runs to the DAL write and stops there.
   *
   * @return the cause of the failure raised inside {@code executePostCreate}
   */
  private static Throwable executePostCreateToTheDalWrite(NeoCrudHandler handler,
      NeoContext context, Tab adTab, NeoFieldFilter filter) throws Exception {
    Method method = NeoCrudHandler.class.getDeclaredMethod("executePostCreate",
        NeoContext.class, Tab.class, String.class, NeoFieldFilter.class,
        DefaultJsonDataService.class, Map.class);
    method.setAccessible(true);
    InvocationTargetException raised = assertThrows(InvocationTargetException.class,
        () -> method.invoke(handler, context, adTab, DAL_ENTITY, filter, null,
            new HashMap<String, String>()));
    return raised.getCause();
  }

  @Test
  @DisplayName("BatchService.forBatchOnly wires a NeoCrudHandler with a null servlet")
  void batchOnlyServiceHasAServletLessCrudHandler() throws Exception {
    BatchService service = BatchService.forBatchOnly();

    Field crudHandlerField = BatchService.class.getDeclaredField("crudHandler");
    crudHandlerField.setAccessible(true);
    NeoCrudHandler crudHandler = (NeoCrudHandler) crudHandlerField.get(service);

    Field servletField = NeoCrudHandler.class.getDeclaredField("servlet");
    servletField.setAccessible(true);

    // This is the premise of the whole defect: on the batch path there IS no servlet to ask.
    assertNull(servletField.get(crudHandler),
        "the batch path must reach the default create path without a servlet");
  }

  @Test
  @DisplayName("A create with a Java qualifier and no servlet fails at the DAL write, not on the servlet")
  void createWithQualifierFailsOnlyAtTheDalWriteNotOnTheServlet() throws Exception {
    JSONObject body = new JSONObject();
    body.put("product", "PROD-1");
    Tab adTab = mock(Tab.class);
    NeoContext context = contextWithQualifier(adTab, QUALIFIER, body);

    try (Pipeline pipeline = new Pipeline()) {
      NeoHandler handler = handlerProtecting(HANDLER_PROTECTED_FIELD);
      pipeline.servletSupport.when(() -> NeoServletSupport.lookupHandler(QUALIFIER))
          .thenReturn(handler);

      // new NeoCrudHandler(null) is exactly what BatchService builds when it has no servlet.
      Throwable cause = executePostCreateToTheDalWrite(new NeoCrudHandler(null), context, adTab,
          passThroughFilter(body));

      // Only the injected null JSON service may be what stopped the create. Before the fix the
      // create never got this far: it died on `this.servlet` at the handler lookup.
      assertInstanceOf(NullPointerException.class, cause);
      String message = cause.getMessage() != null ? cause.getMessage() : "";
      assertFalse(message.contains("lookupHandler"),
          "the handler must not be resolved through the owning servlet: " + message);
      assertFalse(message.contains("servlet"),
          "nothing on the default create path may dereference the servlet: " + message);
    }
  }

  @Test
  @DisplayName("The handler is resolved through the NeoServletSupport static, not the servlet")
  void handlerIsResolvedThroughTheStaticLookup() throws Exception {
    JSONObject body = new JSONObject();
    Tab adTab = mock(Tab.class);
    NeoContext context = contextWithQualifier(adTab, QUALIFIER, body);

    try (Pipeline pipeline = new Pipeline()) {
      NeoHandler handler = handlerProtecting();
      pipeline.servletSupport.when(() -> NeoServletSupport.lookupHandler(anyString()))
          .thenReturn(handler);

      executePostCreateToTheDalWrite(new NeoCrudHandler(null), context, adTab,
          passThroughFilter(body));

      pipeline.servletSupport.verify(() -> NeoServletSupport.lookupHandler(QUALIFIER));
      verify(handler).protectedCreateCalloutFields(context);
    }
  }

  @Test
  @DisplayName("The handler's protected fields still reach the callout cascade on the batch path")
  @SuppressWarnings("unchecked")
  void handlerProtectedFieldsReachTheCascade() throws Exception {
    JSONObject body = new JSONObject();
    body.put("product", "PROD-1");
    Tab adTab = mock(Tab.class);
    NeoContext context = contextWithQualifier(adTab, QUALIFIER, body);

    try (Pipeline pipeline = new Pipeline()) {
      NeoHandler handler = handlerProtecting(HANDLER_PROTECTED_FIELD);
      pipeline.servletSupport.when(() -> NeoServletSupport.lookupHandler(anyString()))
          .thenReturn(handler);

      executePostCreateToTheDalWrite(new NeoCrudHandler(null), context, adTab,
          passThroughFilter(body));

      // ETP-5350: the handler's declaration goes to the SUPPRESSED set (sixth argument), not
      // to the body snapshot. In the snapshot it was inert - that set means "do not overwrite
      // what is already here", and these fields are by their nature absent from the body.
      ArgumentCaptor<Set<String>> suppressedFields = ArgumentCaptor.forClass(Set.class);
      pipeline.cascade.verify(() -> NeoDefaultsCascadeHelper.executeCalloutCascade(eq(context),
          eq(adTab), any(), any(), any(), suppressedFields.capture(), any()));
      assertTrue(suppressedFields.getValue().contains(HANDLER_PROTECTED_FIELD),
          "the handler's declared protected field must be honoured by the cascade");
    }
  }

  @Test
  @DisplayName("A blank Java qualifier skips the lookup entirely")
  void blankQualifierSkipsTheLookup() throws Exception {
    JSONObject body = new JSONObject();
    Tab adTab = mock(Tab.class);
    NeoContext context = contextWithQualifier(adTab, "   ", body);

    try (Pipeline pipeline = new Pipeline()) {
      executePostCreateToTheDalWrite(new NeoCrudHandler(null), context, adTab,
          passThroughFilter(body));

      pipeline.servletSupport.verifyNoInteractions();
    }
  }

  @Test
  @DisplayName("An unknown qualifier (no handler registered) does not break the create")
  void unknownQualifierIsTolerated() throws Exception {
    JSONObject body = new JSONObject();
    Tab adTab = mock(Tab.class);
    NeoContext context = contextWithQualifier(adTab, "no-such-handler", body);

    try (Pipeline pipeline = new Pipeline()) {
      pipeline.servletSupport.when(() -> NeoServletSupport.lookupHandler(anyString()))
          .thenReturn(null);

      Throwable cause = executePostCreateToTheDalWrite(new NeoCrudHandler(null), context, adTab,
          passThroughFilter(body));

      // A missing handler is not an error: the create still runs to the DAL write.
      assertInstanceOf(NullPointerException.class, cause);
      pipeline.cascade.verify(() -> NeoDefaultsCascadeHelper.executeCalloutCascade(eq(context),
          eq(adTab), any(), any(), any(), any(), any()));
    }
  }

  @Test
  @DisplayName("A null SFEntity does not attempt any handler lookup")
  void nullSfEntitySkipsTheLookup() throws Exception {
    JSONObject body = new JSONObject();
    Tab adTab = mock(Tab.class);
    NeoContext context = NeoContext.builder()
        .specName("sales-order")
        .entityName("orderLine")
        .httpMethod("POST")
        .requestBody(body)
        .queryParams(new HashMap<>())
        .adTab(adTab)
        .obContext(mock(OBContext.class))
        .endpointType(NeoEndpointType.CRUD)
        .build();

    try (Pipeline pipeline = new Pipeline()) {
      executePostCreateToTheDalWrite(new NeoCrudHandler(null), context, adTab,
          passThroughFilter(body));

      pipeline.servletSupport.verifyNoInteractions();
    }
  }

  @Test
  @DisplayName("ETP-5669: a fallback pick is not protected from the cascade; a real default is")
  @SuppressWarnings("unchecked")
  void fallbackPicksAreNotProtectedFromTheCascade() throws Exception {
    JSONObject body = new JSONObject();
    body.put("accountingDate", "2026-06-20");
    Tab adTab = mock(Tab.class);
    NeoContext context = contextWithQualifier(adTab, "   ", body);

    try (Pipeline pipeline = new Pipeline()) {
      // After the defaults pass the body holds a first-combo-row period and a genuine default.
      pipeline.crudHelper.when(() -> NeoCrudHelper.snapshotMandatoryBodyFields(any(), any()))
          .thenReturn(new HashSet<>(Set.of("period", "organization")));
      pipeline.mandatoryDefaults.when(() -> NeoMandatoryDefaultsService.injectMandatoryDefaults(
          any(), any(), any(), any(), anyBoolean())).thenAnswer(inv -> {
            context.addFallbackDefault("period");
            return null;
          });

      executePostCreateToTheDalWrite(new NeoCrudHandler(null), context, adTab,
          passThroughFilter(body));

      ArgumentCaptor<Set<String>> protectedFields = ArgumentCaptor.forClass(Set.class);
      pipeline.cascade.verify(() -> NeoDefaultsCascadeHelper.executeCalloutCascade(eq(context),
          eq(adTab), any(), any(), protectedFields.capture(), any(), any()));
      assertFalse(protectedFields.getValue().contains("period"),
          "the DateAcct callout must be free to replace the first-row period");
      assertTrue(protectedFields.getValue().contains("organization"),
          "a genuine default stays protected (ETP-4258)");
    }
  }

  @Test
  @DisplayName("ETP-5669: the cascade's value replaces a fallback pick; a submitted value survives")
  void cascadeValueReachesTheRecordForAFallbackFieldOnly() throws Exception {
    JSONObject body = new JSONObject();
    body.put("accountingDate", "2026-06-20");
    body.put("description", "mine");
    Tab adTab = mock(Tab.class);
    NeoContext context = contextWithQualifier(adTab, "   ", body);

    try (Pipeline pipeline = new Pipeline()) {
      pipeline.crudHelper.when(() -> NeoCrudHelper.snapshotBodyFields(any()))
          .thenReturn(new HashSet<>(Set.of("accountingDate", "description")));
      pipeline.crudHelper.when(() -> NeoCrudHelper.snapshotMandatoryBodyFields(any(), any()))
          .thenReturn(new HashSet<>(Set.of("accountingDate", "description", "period")));
      pipeline.mandatoryDefaults.when(() -> NeoMandatoryDefaultsService.injectMandatoryDefaults(
          any(), any(), any(), any(), anyBoolean())).thenAnswer(inv -> {
            body.put("period", "FIRST-ROW");
            context.addFallbackDefault("period");
            return null;
          });
      // The cascade proposes a value for both; like the real merge, it keeps a protected field
      // that already holds a value.
      pipeline.cascade.when(() -> NeoDefaultsCascadeHelper.executeCalloutCascade(any(), any(),
          any(), any(), any(), any(), any())).thenAnswer(inv -> {
            JSONObject target = inv.getArgument(2);
            Set<String> kept = inv.getArgument(4);
            for (String field : new String[] {"period", "description"}) {
              if (!kept.contains(field) || !target.has(field)) {
                target.put(field, "CASCADE");
              }
            }
            return null;
          });

      executePostCreateToTheDalWrite(new NeoCrudHandler(null), context, adTab,
          passThroughFilter(body));

      assertEquals("CASCADE", body.getString("period"));
      assertEquals("mine", body.getString("description"));
      assertEquals("2026-06-20", body.getString("accountingDate"));
    }
  }

  @Test
  @DisplayName("The cascade sees the body the field filter returned")
  void theFilteredBodyIsWhatTheCascadeSees() throws Exception {
    JSONObject body = new JSONObject();
    body.put("product", "PROD-1");
    Tab adTab = mock(Tab.class);
    NeoContext context = contextWithQualifier(adTab, QUALIFIER, body);

    try (Pipeline pipeline = new Pipeline()) {
      NeoHandler handler = handlerProtecting();
      pipeline.servletSupport.when(() -> NeoServletSupport.lookupHandler(anyString()))
          .thenReturn(handler);

      executePostCreateToTheDalWrite(new NeoCrudHandler(null), context, adTab,
          passThroughFilter(body));

      ArgumentCaptor<JSONObject> captured = ArgumentCaptor.forClass(JSONObject.class);
      pipeline.cascade.verify(() -> NeoDefaultsCascadeHelper.executeCalloutCascade(eq(context),
          eq(adTab), captured.capture(), any(), any(), any(), any()));
      assertEquals("PROD-1", captured.getValue().getString("product"));
    }
  }

  // ── ETP-6481: NeoHandler#completeFilteredWrite on create and update ──────────────────────

  /** Statics the update pipeline reaches before the JSON service; the service itself is null. */
  private static final class UpdatePipeline implements AutoCloseable {
    final MockedStatic<DocTypeResolver> docType = mockStatic(DocTypeResolver.class);
    final MockedStatic<DocumentNoRepreviewHelper> docNo = mockStatic(
        DocumentNoRepreviewHelper.class);
    final MockedStatic<NeoUpdateCalloutRefire> refire = mockStatic(NeoUpdateCalloutRefire.class);
    final MockedStatic<NeoCommercialLinePolicy> linePolicy = mockStatic(
        NeoCommercialLinePolicy.class);
    final MockedStatic<NeoCurrencyPrecision> precision = mockStatic(NeoCurrencyPrecision.class);
    final MockedStatic<NeoServletSupport> servletSupport = mockStatic(NeoServletSupport.class);
    final MockedStatic<NeoTypeCoercionHelper> coercion = mockStatic(NeoTypeCoercionHelper.class);
    /** The bodies handed to the JSON service wrapper, i.e. the bodies that are saved. */
    final List<JSONObject> saved = new ArrayList<>();

    UpdatePipeline() {
      coercion.when(() -> NeoTypeCoercionHelper.wrapForSmartclient(any(), anyString(), any()))
          .thenAnswer(inv -> {
            saved.add(inv.getArgument(0));
            return "{\"data\":{}}";
          });
    }

    @Override
    public void close() {
      coercion.close();
      servletSupport.close();
      precision.close();
      linePolicy.close();
      refire.close();
      docNo.close();
      docType.close();
    }
  }

  private static NeoContext updateContext(Tab adTab, JSONObject body) {
    SFEntity sfEntity = mock(SFEntity.class);
    when(sfEntity.getJavaQualifier()).thenReturn(QUALIFIER);
    return NeoContext.builder()
        .specName("sales-invoice")
        .entityName("lines")
        .httpMethod("PATCH")
        .recordId("LINE-1")
        .requestBody(body)
        .queryParams(new HashMap<>())
        .adTab(adTab)
        .sfEntity(sfEntity)
        .obContext(mock(OBContext.class))
        .endpointType(NeoEndpointType.CRUD)
        .build();
  }

  /** Runs the private {@code executeUpdate} with a null JSON service; returns what it raised. */
  private static Throwable executeUpdateToTheJsonService(NeoContext context,
      NeoFieldFilter filter) throws Exception {
    Method method = NeoCrudHandler.class.getDeclaredMethod("executeUpdate", NeoContext.class,
        String.class, NeoFieldFilter.class, DefaultJsonDataService.class, Map.class);
    method.setAccessible(true);
    InvocationTargetException raised = assertThrows(InvocationTargetException.class,
        () -> method.invoke(new NeoCrudHandler(null), context, "InvoiceLine", filter, null,
            new HashMap<String, String>()));
    return raised.getCause();
  }

  /** What {@code filterWriteRequest} does to a PATCH: drops the read-only tax base. */
  private static NeoFieldFilter droppingTheTaxBase(JSONObject filtered) {
    NeoFieldFilter filter = mock(NeoFieldFilter.class);
    when(filter.filterWriteRequest(any())).thenReturn(filtered);
    return filter;
  }

  private static void assertDecimal(String expected, Object actual) {
    assertEquals(0, new BigDecimal(expected).compareTo(new BigDecimal(String.valueOf(actual))),
        "expected " + expected + " but was " + actual);
  }

  @Test
  @DisplayName("ETP-6481: update calls the hook after the amounts, on the body that is saved")
  void updateCompletesTheFilteredWriteAfterTheAmountsOnTheSavedBody() throws Exception {
    JSONObject filtered = new JSONObject();
    filtered.put("invoicedQuantity", 20);
    Tab adTab = mock(Tab.class);
    NeoContext context = updateContext(adTab, new JSONObject().put("invoicedQuantity", 20));
    NeoHandler handler = mock(NeoHandler.class);
    List<String> order = new ArrayList<>();
    org.mockito.Mockito.doAnswer(inv -> {
      order.add("hook");
      assertEquals(490, ((JSONObject) inv.getArgument(1)).getInt("lineNetAmount"),
          "the hook must see the net the amounts step injected");
      return null;
    }).when(handler).completeFilteredWrite(any(), any());

    try (UpdatePipeline pipeline = new UpdatePipeline()) {
      pipeline.servletSupport.when(() -> NeoServletSupport.lookupHandler(QUALIFIER))
          .thenReturn(handler);
      pipeline.linePolicy.when(() -> NeoCommercialLinePolicy.injectCommercialAmounts(any(), any()))
          .thenAnswer(inv -> {
            order.add("amounts");
            ((JSONObject) inv.getArgument(0)).put("lineNetAmount", 490);
            return null;
          });

      Throwable cause = executeUpdateToTheJsonService(context, droppingTheTaxBase(filtered));

      assertEquals(List.of("amounts", "hook"), order);
      verify(handler).completeFilteredWrite(eq(context), same(filtered));
      assertEquals(1, pipeline.saved.size());
      assertSame(filtered, pipeline.saved.get(0), "the hook ran on the body that is saved");
      // Batch path: no servlet, so the create stops only at the null JSON service.
      assertInstanceOf(NullPointerException.class, cause);
      assertFalse(String.valueOf(cause.getMessage()).contains("servlet"), cause.getMessage());
    }
  }

  @Test
  @DisplayName("ETP-6481: a tax base dropped by the filter is back as the net in the saved update")
  void updateRestoresTheTaxBaseTheFilterDroppedAsTheNet() throws Exception {
    for (NeoHandler handler : new NeoHandler[] {new SalesInvoiceLineHandler(),
        new PurchaseInvoiceLineHandler()}) {
      // The caller patched the quantity and sent a tax base; the filter dropped the tax base.
      JSONObject raw = new JSONObject().put("invoicedQuantity", 20).put("taxableAmount", 123);
      JSONObject filtered = new JSONObject().put("invoicedQuantity", 20);
      Tab adTab = mock(Tab.class);
      NeoContext context = updateContext(adTab, raw);

      try (UpdatePipeline pipeline = new UpdatePipeline()) {
        pipeline.servletSupport.when(() -> NeoServletSupport.lookupHandler(QUALIFIER))
            .thenReturn(handler);
        pipeline.linePolicy.when(
            () -> NeoCommercialLinePolicy.injectCommercialAmounts(any(), any()))
            .thenAnswer(inv -> {
              ((JSONObject) inv.getArgument(0)).put("lineNetAmount", 490);
              return null;
            });

        executeUpdateToTheJsonService(context, droppingTheTaxBase(filtered));

        assertDecimal("490", pipeline.saved.get(0).get("taxableAmount"));
      }
    }
  }

  @Test
  @DisplayName("ETP-6481: an update with no customization saves the body untouched")
  void updateWithoutACustomizationSavesTheBodyUntouched() throws Exception {
    JSONObject filtered = new JSONObject().put("invoicedQuantity", 20);
    Tab adTab = mock(Tab.class);
    NeoContext context = updateContext(adTab, new JSONObject().put("invoicedQuantity", 20));

    try (UpdatePipeline pipeline = new UpdatePipeline()) {
      pipeline.servletSupport.when(() -> NeoServletSupport.lookupHandler(QUALIFIER))
          .thenReturn(null);

      Throwable cause = executeUpdateToTheJsonService(context, droppingTheTaxBase(filtered));

      assertInstanceOf(NullPointerException.class, cause);
      assertFalse(pipeline.saved.get(0).has("taxableAmount"));
    }
  }

  @Test
  @DisplayName("ETP-6481: create calls the hook after the amounts, on the body that is saved")
  void createCompletesTheFilteredWriteAfterTheAmountsOnTheSavedBody() throws Exception {
    JSONObject body = new JSONObject().put("product", "PROD-1");
    Tab adTab = mock(Tab.class);
    NeoContext context = contextWithQualifier(adTab, QUALIFIER, body);
    NeoHandler handler = handlerProtecting();
    List<String> order = new ArrayList<>();
    org.mockito.Mockito.doAnswer(inv -> {
      order.add("hook");
      assertEquals(245, ((JSONObject) inv.getArgument(1)).getInt("lineNetAmount"));
      return null;
    }).when(handler).completeFilteredWrite(any(), any());

    try (Pipeline pipeline = new Pipeline()) {
      pipeline.servletSupport.when(() -> NeoServletSupport.lookupHandler(anyString()))
          .thenReturn(handler);
      pipeline.linePolicy.when(() -> NeoCommercialLinePolicy.injectCommercialAmounts(any(), any()))
          .thenAnswer(inv -> {
            order.add("amounts");
            ((JSONObject) inv.getArgument(0)).put("lineNetAmount", 245);
            return null;
          });

      // new NeoCrudHandler(null): the batch path reaches the hook without a servlet.
      Throwable cause = executePostCreateToTheDalWrite(new NeoCrudHandler(null), context, adTab,
          passThroughFilter(body));

      assertEquals(List.of("amounts", "hook"), order);
      verify(handler).completeFilteredWrite(eq(context), same(body));
      assertInstanceOf(NullPointerException.class, cause);
      assertFalse(String.valueOf(cause.getMessage()).contains("servlet"), cause.getMessage());
    }
  }

  @Test
  @DisplayName("ETP-6481: a sales line created with an explicit tax and taxableAmount 0 saves the net")
  void salesInvoiceLineCreateWithAnExplicitTaxSavesTheTaxBaseAsTheNet() throws Exception {
    for (JSONObject body : new JSONObject[] {
        new JSONObject().put("tax", "TAX21").put("taxableAmount", 0),
        new JSONObject().put("tax", "TAX21")}) {
      Tab adTab = mock(Tab.class);
      NeoContext context = contextWithQualifier(adTab, QUALIFIER, body);

      try (Pipeline pipeline = new Pipeline()) {
        pipeline.servletSupport.when(() -> NeoServletSupport.lookupHandler(anyString()))
            .thenReturn(new SalesInvoiceLineHandler());
        pipeline.linePolicy.when(
            () -> NeoCommercialLinePolicy.injectCommercialAmounts(any(), any()))
            .thenAnswer(inv -> {
              ((JSONObject) inv.getArgument(0)).put("lineNetAmount", 245);
              return null;
            });

        executePostCreateToTheDalWrite(new NeoCrudHandler(null), context, adTab,
            passThroughFilter(body));

        assertDecimal("245", body.get("taxableAmount"));
      }
    }
  }

  @Test
  @DisplayName("ETP-6481: the default completeFilteredWrite leaves the body alone")
  void theDefaultCompleteFilteredWriteIsANoOp() throws Exception {
    NeoHandler plain = new NeoHandler() {
      @Override
      public NeoResponse handle(NeoContext context) {
        return null;
      }
    };
    JSONObject body = new JSONObject().put("lineNetAmount", 5);

    plain.completeFilteredWrite(null, body);

    assertEquals("{\"lineNetAmount\":5}", body.toString());
  }

  // ── ETP-6822: contact create, billing fields on the body that is saved ──────

  private static JSONObject contactBody() throws Exception {
    return new JSONObject().put("name", "Empresa Test").put("paymentMethod", "PM")
        .put("priceList", "CALLER_PL");
  }

  private static SFEntity contactsEntity(Tab adTab) {
    SFSpec spec = mock(SFSpec.class);
    when(spec.getName()).thenReturn("contacts");
    when(spec.getId()).thenReturn("spec-contacts");
    SFEntity entity = mock(SFEntity.class);
    when(entity.getName()).thenReturn("businessPartner");
    when(entity.getETGOSFSpec()).thenReturn(spec);
    when(entity.getADTab()).thenReturn(adTab);
    when(entity.isPost()).thenReturn(true);
    return entity;
  }

  /**
   * A default write step that runs the real {@code executePostCreate}, as
   * {@code handleDefault} does for a POST, and then stops the request.
   */
  private static NeoCrudHandler createUpToTheDalWrite() {
    return mock(NeoCrudHandler.class, invocation -> {
      if (!"handleDefault".equals(invocation.getMethod().getName())) {
        return null;
      }
      NeoContext context = invocation.getArgument(0);
      assertInstanceOf(NullPointerException.class, executePostCreateToTheDalWrite(
          new NeoCrudHandler(null), context, context.getAdTab(),
          passThroughFilter(context.getRequestBody())));
      return NeoResponse.error(400, "stopped at the DAL write");
    });
  }

  /** The defaults step fills billing preferences the caller may not have sent. */
  private static void stubBillingDefaults(Pipeline pipeline) {
    pipeline.mandatoryDefaults.when(() -> NeoMandatoryDefaultsService.injectMandatoryDefaults(
        any(), any(), any(), any(), anyBoolean())).thenAnswer(invocation -> {
          JSONObject body = invocation.getArgument(0);
          if (!body.has("priceList")) {
            body.put("priceList", "DEFAULT_PL");
          }
          body.put("paymentTerms", "PT_DEF");
          body.put("paymentTerms$_identifier", "30 días");
          return null;
        });
  }

  private static List<JSONObject> captureSavedBodies(Pipeline pipeline) {
    List<JSONObject> saved = new ArrayList<>();
    pipeline.coercion.when(() -> NeoTypeCoercionHelper.wrapForSmartclient(any(), anyString(),
        any())).thenAnswer(invocation -> {
          saved.add(new JSONObject(invocation.getArgument(0).toString()));
          return "{\"data\":{}}";
        });
    return saved;
  }

  private static void assertOnlyCallerBillingFieldsSaved(List<JSONObject> saved) {
    assertEquals(1, saved.size(), "the create must reach the DAL write once");
    JSONObject body = saved.get(0);
    assertEquals("PM", body.optString("paymentMethod", null));
    assertEquals("CALLER_PL", body.optString("priceList", null));
    assertFalse(body.has("paymentTerms"), body.toString());
    assertFalse(body.has("paymentTerms$_identifier"), body.toString());
  }

  @Test
  @DisplayName("ETP-6822: REST single saves the caller's billing fields, not the defaulted ones")
  void restSingleContactCreateSavesOnlyTheCallerBillingFields() throws Exception {
    Tab adTab = mock(Tab.class);
    NeoContext context = NeoContext.builder()
        .specName("contacts").entityName("businessPartner").httpMethod("POST")
        .requestBody(contactBody()).queryParams(new HashMap<>())
        .adTab(adTab).sfEntity(contactsEntity(adTab)).obContext(mock(OBContext.class))
        .endpointType(NeoEndpointType.CRUD).build();

    try (Pipeline pipeline = new Pipeline(Mockito.CALLS_REAL_METHODS);
         MockedStatic<NeoExtensionIndex> index = mockStatic(NeoExtensionIndex.class)) {
      index.when(() -> NeoExtensionIndex.resolve(eq("contacts"), eq("businessPartner"), any()))
          .thenReturn(new BusinessPartnerHandler());
      stubBillingDefaults(pipeline);
      List<JSONObject> saved = captureSavedBodies(pipeline);

      NeoServletSupport.handleWithHooks(null, context, createUpToTheDalWrite(),
          NeoExtensionChannel.REST_SINGLE);

      assertOnlyCallerBillingFieldsSaved(saved);
    }
  }

  @Test
  @DisplayName("ETP-6822: a /batch create saves the caller's billing fields, not the defaulted ones")
  @SuppressWarnings("unchecked")
  void batchContactCreateSavesOnlyTheCallerBillingFields() throws Exception {
    Tab adTab = mock(Tab.class);
    SFEntity entity = contactsEntity(adTab);
    SFSpec spec = entity.getETGOSFSpec();
    OBDal obDal = mock(OBDal.class);
    OBCriteria<SFEntity> criteria = mock(OBCriteria.class);
    when(obDal.createCriteria(SFEntity.class)).thenReturn(criteria);
    when(criteria.list()).thenReturn(Collections.singletonList(entity));
    BatchService service = BatchService.forBatchOnly();
    Field crudHandlerField = BatchService.class.getDeclaredField("crudHandler");
    crudHandlerField.setAccessible(true);
    crudHandlerField.set(service, createUpToTheDalWrite());
    JSONArray operations = new JSONArray().put(new JSONObject().put("id", "bp")
        .put("spec", "contacts").put("entity", "businessPartner").put("body", contactBody()));

    Answer<Object> realButFindSpec = invocation ->
        "findSpec".equals(invocation.getMethod().getName()) ? spec : invocation.callRealMethod();
    try (Pipeline pipeline = new Pipeline(realButFindSpec);
         MockedStatic<NeoExtensionIndex> index = mockStatic(NeoExtensionIndex.class);
         MockedStatic<OBDal> dal = mockStatic(OBDal.class);
         MockedStatic<NeoAccessHelper> access = mockStatic(NeoAccessHelper.class);
         MockedStatic<NeoAccountingAccessPolicy> accounting =
             mockStatic(NeoAccountingAccessPolicy.class)) {
      index.when(() -> NeoExtensionIndex.resolve(eq("contacts"), eq("businessPartner"), any()))
          .thenReturn(new BusinessPartnerHandler());
      dal.when(OBDal::getInstance).thenReturn(obDal);
      access.when(() -> NeoAccessHelper.hasWindowAccessForSpec(any(), any())).thenReturn(true);
      accounting.when(() -> NeoAccountingAccessPolicy.isEntityNameAllowed(any(), any()))
          .thenReturn(true);
      stubBillingDefaults(pipeline);
      List<JSONObject> saved = captureSavedBodies(pipeline);

      service.executeBatch(operations);

      assertOnlyCallerBillingFieldsSaved(saved);
    }
  }

  /** Clearing a mandatory field on an update, which the database may well allow. */
  @Nested
  @DisplayName("update: a mandatory field that holds a value cannot be cleared")
  class UpdateClearingAMandatoryField {

    private static final String AMOUNT_REFERENCE = "12";
    private static final String DATE_REFERENCE = "15";
    private static final String SEARCH_REFERENCE = "30";

    private final Tab adTab = mock(Tab.class);
    private final Entity dalEntity = mock(Entity.class);
    private final List<Column> columns = new ArrayList<>();
    private final OBDal obDal = mock(OBDal.class);
    @SuppressWarnings("unchecked")
    private final OBCriteria<BaseOBObject> criteria = mock(OBCriteria.class);

    /** The API key differs from the DAL name on purpose: the caller's keys must be translated. */
    private void column(String apiKey, String property, String referenceId, boolean mandatory) {
      Reference reference = mock(Reference.class);
      when(reference.getId()).thenReturn(referenceId);
      Column column = mock(Column.class);
      when(column.isActive()).thenReturn(true);
      when(column.isMandatory()).thenReturn(mandatory);
      when(column.isKeyColumn()).thenReturn(false);
      when(column.getReference()).thenReturn(reference);
      when(column.getDBColumnName()).thenReturn("COL_" + apiKey);
      Property dalProperty = mock(Property.class);
      when(dalProperty.getName()).thenReturn(property);
      when(dalProperty.isPrimitive()).thenReturn(!SEARCH_REFERENCE.equals(referenceId));
      when(dalEntity.getPropertyByColumnName("COL_" + apiKey)).thenReturn(dalProperty);
      columns.add(column);
    }

    /** Runs the update for a body the client sent; {@code hook} plays the pre-hook. */
    private Throwable update(JSONObject body, Consumer<JSONObject> hook, List<JSONObject> saved)
        throws Exception {
      Table table = mock(Table.class);
      when(table.getId()).thenReturn("TABLE-1");
      when(table.getADColumnList()).thenReturn(columns);
      when(adTab.getTable()).thenReturn(table);
      when(dalEntity.getName()).thenReturn("Partner");
      ModelProvider provider = mock(ModelProvider.class);
      when(provider.getEntityByTableId("TABLE-1")).thenReturn(dalEntity);
      when(obDal.<BaseOBObject>createCriteria("Partner")).thenReturn(criteria);
      NeoFieldFilter filter = mock(NeoFieldFilter.class);
      when(filter.resolveWritablePropName(anyString()))
          .thenAnswer(inv -> "limit".equals(inv.getArgument(0)) ? "creditLimit"
              : inv.getArgument(0));
      when(filter.filterWriteRequest(any())).thenAnswer(inv -> {
        JSONObject sent = inv.getArgument(0);
        JSONObject target = sent.optJSONObject("data") != null ? sent.getJSONObject("data") : sent;
        if (target.has("limit")) {
          target.put("creditLimit", target.remove("limit"));
        }
        return target;
      });
      NeoContext context = updateContext(adTab, body);
      NeoMandatoryFieldValidator.rememberFieldsSentEmpty(context);
      hook.accept(body);

      try (UpdatePipeline pipeline = new UpdatePipeline();
           MockedStatic<ModelProvider> model = mockStatic(ModelProvider.class);
           MockedStatic<OBDal> dal = mockStatic(OBDal.class)) {
        model.when(ModelProvider::getInstance).thenReturn(provider);
        dal.when(OBDal::getInstance).thenReturn(obDal);
        Throwable raised = executeUpdateToTheJsonService(context, filter);
        saved.addAll(pipeline.saved);
        return raised;
      }
    }

    private void assertRefused(JSONObject body, String... fields) throws Exception {
      List<JSONObject> saved = new ArrayList<>();
      try (MockedStatic<NeoErrorResponses> errors = mockStatic(NeoErrorResponses.class)) {
        Throwable raised = update(body, sent -> { }, saved);

        MissingRequiredFieldsException refusal = assertInstanceOf(
            MissingRequiredFieldsException.class, raised);
        assertEquals(List.of(fields), refusal.getFields());
        assertTrue(saved.isEmpty(), "nothing is saved");
        errors.verify(NeoErrorResponses::rollbackUnlessBatchOwned);
      }
    }

    private void assertSaved(JSONObject body, Consumer<JSONObject> hook)
        throws Exception {
      List<JSONObject> saved = new ArrayList<>();
      try (MockedStatic<NeoErrorResponses> errors = mockStatic(NeoErrorResponses.class)) {
        // The JSON service is null: reaching it is what "accepted" looks like here.
        assertInstanceOf(NullPointerException.class, update(body, hook, saved));
        assertEquals(1, saved.size());
        errors.verify(NeoErrorResponses::rollbackUnlessBatchOwned, never());
      }
    }

    @ParameterizedTest
    @ValueSource(strings = { "null", "\"\"", "\"   \"" })
    @DisplayName("null, an empty string and spaces are refused over a stored amount")
    void clearingAStoredAmountIsRefused(String sent) throws Exception {
      column("limit", "creditLimit", AMOUNT_REFERENCE, true);
      when(criteria.uniqueResult()).thenReturn(new BigDecimal("500"));

      assertRefused(new JSONObject("{\"limit\":" + sent + "}"), "creditLimit");
    }

    @Test
    @DisplayName("a body wrapped under data is checked the same way")
    void aWrappedBodyIsChecked() throws Exception {
      column("limit", "creditLimit", AMOUNT_REFERENCE, true);
      when(criteria.uniqueResult()).thenReturn(new BigDecimal("500"));

      assertRefused(new JSONObject("{\"data\":{\"limit\":null}}"), "creditLimit");
    }

    @Test
    @DisplayName("every cleared field is named; one already empty is not")
    void everyClearedFieldIsNamed() throws Exception {
      column("limit", "creditLimit", AMOUNT_REFERENCE, true);
      column("promised", "promised", DATE_REFERENCE, true);
      column("product", "product", SEARCH_REFERENCE, true);
      column("note", "note", "10", true);
      when(criteria.uniqueResult()).thenReturn(
          new Object[] { new BigDecimal("0"), null, "PROD-1", "  " });

      assertRefused(new JSONObject(
          "{\"limit\":null,\"promised\":null,\"product\":null,\"note\":null}"),
          "creditLimit", "product");
    }

    @Test
    @DisplayName("an old NULL sent back is accepted")
    void aStoredNullSentBackIsAccepted() throws Exception {
      column("limit", "creditLimit", AMOUNT_REFERENCE, true);
      when(criteria.uniqueResult()).thenReturn(null);

      assertSaved(new JSONObject("{\"limit\":null}"), sent -> { });
      verify(criteria).uniqueResult();
    }

    @Test
    @DisplayName("a value the hook fills in is accepted, without reading the record")
    void aFieldTheHookFillsIsAccepted() throws Exception {
      column("promised", "promised", DATE_REFERENCE, true);

      assertSaved(new JSONObject("{\"promised\":null}"), sent -> put(sent, "9999-12-31"));
      verify(obDal, never()).createCriteria(anyString());
    }

    @Test
    @DisplayName("a value the hook blanks is not blamed on the caller")
    void aFieldTheHookBlanksIsNotTheCallers() throws Exception {
      column("promised", "promised", DATE_REFERENCE, true);

      assertSaved(new JSONObject("{\"promised\":\"2026-12-23\"}"),
          sent -> put(sent, JSONObject.NULL));
      verify(obDal, never()).createCriteria(anyString());
    }

    @Test
    @DisplayName("optional and untouched fields are left alone, without reading the record")
    void optionalAndUntouchedFieldsAreNotChecked() throws Exception {
      column("limit", "creditLimit", AMOUNT_REFERENCE, true);
      column("note", "note", "10", false);

      assertSaved(new JSONObject("{\"note\":null}"), sent -> { });
      assertSaved(new JSONObject("{\"note\":\"hello\"}"), sent -> { });
      verify(obDal, never()).createCriteria(anyString());
    }

    private void put(JSONObject body, Object value) {
      try {
        body.put("promised", value);
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
    }
  }
}
