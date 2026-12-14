/*
 *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance
 * with the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Connection;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.order.Order;
import org.openbravo.model.common.order.OrderLine;
import org.openbravo.model.financialmgmt.tax.TaxRate;
import org.openbravo.model.pricing.pricelist.PriceList;

import com.etendoerp.go.schemaforge.util.NeoDateFormat;

/**
 * Unit tests for {@link OrderLineHandler}.
 *
 * @covers com.etendoerp.go.schemaforge.OrderLineHandler
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class OrderLineHandlerTest {

  private OrderLineHandler handler;

  @Mock private OBDal obDal;

  private MockedStatic<OBDal> obDalMock;
  private MockedStatic<DiscountLineFilter> discountFilterMock;
  private MockedStatic<LineCalloutTaxRateHelper> taxRateHelperMock;
  private MockedStatic<NeoCommercialLinePolicy> commercialLinePolicyMock;

  @BeforeEach
  void setUp() {
    handler = new OrderLineHandler();
    obDalMock = mockStatic(OBDal.class);
    discountFilterMock = mockStatic(DiscountLineFilter.class);
    taxRateHelperMock = mockStatic(LineCalloutTaxRateHelper.class);
    commercialLinePolicyMock = mockStatic(NeoCommercialLinePolicy.class);

    obDalMock.when(OBDal::getInstance).thenReturn(obDal);
  }

  @AfterEach
  void tearDown() {
    obDalMock.close();
    discountFilterMock.close();
    taxRateHelperMock.close();
    commercialLinePolicyMock.close();
  }

  @Nested
  @DisplayName("handle")
  class Handle {
    @Test
    void nonCrudEndpointReturnsNull() {
      NeoContext ctx = NeoContext.builder()
          .specName("sales-order").entityName("lines")
          .httpMethod("POST").endpointType(NeoEndpointType.SELECTOR).build();
      assertNull(handler.handle(ctx));
    }

    @Test
    void getRequestReturnsNull() {
      NeoContext ctx = NeoContext.builder()
          .specName("sales-order").entityName("lines")
          .httpMethod("GET").endpointType(NeoEndpointType.CRUD).build();
      assertNull(handler.handle(ctx));
    }

    @Test
    void postWithNoBodyReturnsNull() {
      NeoContext ctx = NeoContext.builder()
          .specName("sales-order").entityName("lines")
          .httpMethod("POST").endpointType(NeoEndpointType.CRUD)
          .requestBody(null).build();
      assertNull(handler.handle(ctx));
    }

    @Test
    void postWithNoGrossUnitPriceReturnsNull() throws Exception {
      JSONObject body = new JSONObject();
      body.put("unitPrice", "100");
      NeoContext ctx = NeoContext.builder()
          .specName("sales-order").entityName("lines")
          .httpMethod("POST").endpointType(NeoEndpointType.CRUD)
          .requestBody(body).build();
      assertNull(handler.handle(ctx));
    }
  }

  @Nested
  @DisplayName("afterHandle")
  class AfterHandle {
    @Test
    void nonCrudEndpointReturnsNull() {
      NeoContext ctx = NeoContext.builder()
          .specName("sales-order").entityName("lines")
          .httpMethod("GET").endpointType(NeoEndpointType.SELECTOR).build();
      assertNull(handler.afterHandle(ctx));
    }

    @Test
    void getRequestCallsDiscountFilter() {
      NeoContext ctx = NeoContext.builder()
          .specName("sales-order").entityName("lines")
          .httpMethod("GET").endpointType(NeoEndpointType.CRUD).build();

      discountFilterMock.when(() -> DiscountLineFilter.filterFromResponse(any()))
          .thenReturn(null);

      handler.afterHandle(ctx);
      discountFilterMock.verify(() -> DiscountLineFilter.filterFromResponse(ctx));
    }

    // ── ETP-4941: productCode enrichment ──────────────────────────────────

    /**
     * GET on order/purchase-order/quotation lines must inject {@code productCode} (M_Product.Value)
     * into each line, resolved against {@code c_orderline} — mutates the response body in place
     * so it's visible regardless of whether DiscountLineFilter later replaces the response.
     */
    @Test
    void getRequestEnrichesProductCodeFromCOrderline() throws Exception {
      JSONObject line = new JSONObject().put("id", "line-1");
      JSONArray dataArr = new JSONArray().put(line);
      JSONObject body = new JSONObject().put("response", new JSONObject().put("data", dataArr));

      NeoContext ctx = NeoContext.builder()
          .specName("sales-order").entityName("lines")
          .httpMethod("GET").endpointType(NeoEndpointType.CRUD)
          .previousResult(NeoResponse.ok(body)).build();

      Connection conn = ProductCodeQueryTestSupport.mockSingleRowProductCodeQuery(
          obDal, "line-1", "SKU-ORDER-1");

      discountFilterMock.when(() -> DiscountLineFilter.filterFromResponse(any()))
          .thenReturn(null);

      handler.afterHandle(ctx);

      assertEquals("SKU-ORDER-1", line.getString("productCode"));

      org.mockito.ArgumentCaptor<String> sqlCaptor =
          org.mockito.ArgumentCaptor.forClass(String.class);
      verify(conn).prepareStatement(sqlCaptor.capture());
      assertEquals(true, sqlCaptor.getValue().contains("c_orderline"));
    }

    /**
     * A line whose product has no SKU (blank {@code M_Product.Value}) must NOT get a
     * {@code productCode} field written — the frontend's {@code resolveProductCode} then falls
     * back to "—", per the ETP-4941 acceptance criteria (never the line number).
     */
    @Test
    void getRequestLeavesProductCodeAbsentWhenSkuBlank() throws Exception {
      JSONObject line = new JSONObject().put("id", "line-no-sku");
      JSONArray dataArr = new JSONArray().put(line);
      JSONObject body = new JSONObject().put("response", new JSONObject().put("data", dataArr));

      NeoContext ctx = NeoContext.builder()
          .specName("sales-order").entityName("lines")
          .httpMethod("GET").endpointType(NeoEndpointType.CRUD)
          .previousResult(NeoResponse.ok(body)).build();

      // lineId=null: getString(1) is only read once the blank-SKU check passes, so it must not
      // be stubbed here — a blank getString(2) short-circuits before reaching it.
      ProductCodeQueryTestSupport.mockSingleRowProductCodeQuery(obDal, null, "");

      discountFilterMock.when(() -> DiscountLineFilter.filterFromResponse(any()))
          .thenReturn(null);

      handler.afterHandle(ctx);

      assertEquals(false, line.has("productCode"));
    }

    @Test
    void patchWithNoBodyReturnsNull() {
      NeoContext ctx = NeoContext.builder()
          .specName("sales-order").entityName("lines")
          .httpMethod("PATCH").endpointType(NeoEndpointType.CRUD)
          .requestBody(null).build();
      assertNull(handler.afterHandle(ctx));
    }

    @Test
    void patchWithoutUnitPriceReturnsNull() throws Exception {
      JSONObject body = new JSONObject();
      body.put("description", "test");
      NeoContext ctx = NeoContext.builder()
          .specName("sales-order").entityName("lines")
          .httpMethod("PATCH").endpointType(NeoEndpointType.CRUD)
          .requestBody(body).build();
      assertNull(handler.afterHandle(ctx));
    }

    @Test
    void patchWithoutRecordIdReturnsNull() throws Exception {
      JSONObject body = new JSONObject();
      body.put("unitPrice", "100");
      NeoContext ctx = NeoContext.builder()
          .specName("sales-order").entityName("lines")
          .httpMethod("PATCH").endpointType(NeoEndpointType.CRUD)
          .requestBody(body).recordId(null).build();
      assertNull(handler.afterHandle(ctx));
    }

    @Test
    void patchWithNonTaxInclusivePriceListReturnsNull() throws Exception {
      JSONObject body = new JSONObject();
      body.put("unitPrice", "100");

      OrderLine line = mock(OrderLine.class);
      Order order = mock(Order.class);
      PriceList priceList = mock(PriceList.class);

      when(obDal.get(OrderLine.class, "line-id")).thenReturn(line);
      when(line.getSalesOrder()).thenReturn(order);
      when(order.getPriceList()).thenReturn(priceList);
      when(priceList.isPriceIncludesTax()).thenReturn(false);

      NeoContext ctx = NeoContext.builder()
          .specName("sales-order").entityName("lines")
          .httpMethod("PATCH").endpointType(NeoEndpointType.CRUD)
          .requestBody(body).recordId("line-id").build();

      assertNull(handler.afterHandle(ctx));
    }

    @Test
    void deleteReturnsNull() {
      NeoContext ctx = NeoContext.builder()
          .specName("sales-order").entityName("lines")
          .httpMethod("DELETE").endpointType(NeoEndpointType.CRUD).build();
      assertNull(handler.afterHandle(ctx));
    }
  }

  @Nested
  @DisplayName("afterCallout")
  class AfterCallout {
    @Test
    void delegatesToTaxRateHelper() {
      NeoContext ctx = NeoContext.builder()
          .specName("sales-order").entityName("lines")
          .httpMethod("POST").endpointType(NeoEndpointType.CALLOUT).build();

      taxRateHelperMock.when(() -> LineCalloutTaxRateHelper.augmentTaxRate(any()))
          .thenReturn(null);

      handler.afterCallout(ctx);
      taxRateHelperMock.verify(() -> LineCalloutTaxRateHelper.augmentTaxRate(ctx));
    }
  }

  @Nested
  @DisplayName("completeFilteredWrite")
  class CompleteFilteredWrite {
    private static final String ORDER_ID = "ORDER1";
    private final Date headerDate = Date.from(
        LocalDate.of(2026, 8, 3).atStartOfDay(ZoneId.systemDefault()).toInstant());
    private final String expectedDate = NeoDateFormat.toWireDate(headerDate);

    private NeoContext ctx(String method) {
      return NeoContext.builder().specName("sales-order").entityName("lines")
          .httpMethod(method).endpointType(NeoEndpointType.CRUD).build();
    }

    private void headerWith(Date date) {
      Order order = mock(Order.class);
      when(order.getOrderDate()).thenReturn(date);
      when(obDal.get(Order.class, ORDER_ID)).thenReturn(order);
    }

    @Test
    void postWithSalesOrderAndNoOrderDateInheritsHeaderDate() throws Exception {
      headerWith(headerDate);
      JSONObject body = new JSONObject().put("salesOrder", ORDER_ID);
      handler.completeFilteredWrite(ctx("POST"), body);
      assertEquals("2026-08-03", body.getString("orderDate"));
      assertEquals(expectedDate, body.getString("orderDate"));
    }

    @Test
    void postWithOnlyParentIdInheritsHeaderDate() throws Exception {
      headerWith(headerDate);
      JSONObject body = new JSONObject().put("parentId", ORDER_ID);
      handler.completeFilteredWrite(ctx("POST"), body);
      assertEquals(expectedDate, body.getString("orderDate"));
    }

    @Test
    void postWithEmptyOrderDateInheritsHeaderDate() throws Exception {
      headerWith(headerDate);
      JSONObject body = new JSONObject().put("salesOrder", ORDER_ID).put("orderDate", "");
      handler.completeFilteredWrite(ctx("POST"), body);
      assertEquals(expectedDate, body.getString("orderDate"));
    }

    @Test
    void postWithJsonNullOrderDateInheritsHeaderDate() throws Exception {
      headerWith(headerDate);
      JSONObject body = new JSONObject().put("salesOrder", ORDER_ID)
          .put("orderDate", JSONObject.NULL);
      handler.completeFilteredWrite(ctx("POST"), body);
      assertEquals(expectedDate, body.getString("orderDate"));
    }

    @Test
    void postWithExplicitOrderDateKeepsIt() throws Exception {
      JSONObject body = new JSONObject().put("salesOrder", ORDER_ID).put("orderDate", "2026-01-15");
      handler.completeFilteredWrite(ctx("POST"), body);
      assertEquals("2026-01-15", body.getString("orderDate"));
      verify(obDal, never()).get(any(Class.class), any(String.class));
    }

    @Test
    void postWithoutOrderReferenceLeavesBodyUntouched() throws Exception {
      JSONObject body = new JSONObject().put("orderedQuantity", 1);
      handler.completeFilteredWrite(ctx("POST"), body);
      assertEquals("{\"orderedQuantity\":1}", body.toString());
    }

    @Test
    void postWithUnknownOrderLeavesBodyUntouched() throws Exception {
      when(obDal.get(Order.class, ORDER_ID)).thenReturn(null);
      JSONObject body = new JSONObject().put("salesOrder", ORDER_ID);
      handler.completeFilteredWrite(ctx("POST"), body);
      assertEquals(false, body.has("orderDate"));
    }

    @Test
    void postWithHeaderWithoutDateLeavesBodyUntouched() throws Exception {
      headerWith(null);
      JSONObject body = new JSONObject().put("salesOrder", ORDER_ID);
      handler.completeFilteredWrite(ctx("POST"), body);
      assertEquals(false, body.has("orderDate"));
    }

    @Test
    void lookupFailureIsSwallowed() throws Exception {
      when(obDal.get(Order.class, ORDER_ID)).thenThrow(new RuntimeException("boom"));
      JSONObject body = new JSONObject().put("salesOrder", ORDER_ID);
      assertDoesNotThrow(() -> handler.completeFilteredWrite(ctx("POST"), body));
      assertEquals(false, body.has("orderDate"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PATCH", "PUT"})
    void updateDoesNotTouchOrderDate(String method) throws Exception {
      headerWith(headerDate);
      NeoContext update = NeoContext.builder().specName("sales-order").entityName("lines")
          .httpMethod(method).recordId("LINE1").endpointType(NeoEndpointType.CRUD).build();
      JSONObject body = new JSONObject().put("salesOrder", ORDER_ID).put("orderedQuantity", 2);
      handler.completeFilteredWrite(update, body);
      assertEquals(false, body.has("orderDate"));
      verify(obDal, never()).get(any(Class.class), any(String.class));
    }

    @Test
    void nullBodyIsIgnored() {
      assertDoesNotThrow(() -> handler.completeFilteredWrite(ctx("POST"), null));
    }
  }
}
