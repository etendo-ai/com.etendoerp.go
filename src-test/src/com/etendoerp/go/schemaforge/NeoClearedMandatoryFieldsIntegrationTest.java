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
 * All portions are Copyright © 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.ui.Tab;
import org.openbravo.model.common.order.Order;
import org.openbravo.test.base.OBBaseTest;

/**
 * Database coverage of the rule that refuses clearing a mandatory field on update: what
 * {@code findClearedMandatoryFields} reads from the record, through real DAL projections, filters
 * and session state.
 *
 * <p>The record is a sales order, whose {@code DatePromised} (date), {@code FreightAmt} (amount) and
 * {@code BillTo_ID} (reference) are mandatory in the dictionary and nullable in the table. The
 * sample orders are processed, so a test that needs them NULL unprocesses the order first, inside
 * its own transaction. Every test rolls back.
 *
 * @covers com.etendoerp.go.schemaforge.NeoMandatoryFieldValidator
 */
public class NeoClearedMandatoryFieldsIntegrationTest extends OBBaseTest {

  private static final String SALES_ORDER_HEADER_TAB_ID = "186";
  /** Role and user of the F&amp;B client with access to the US West Coast organization only. */
  private static final String US_WEST_ROLE_ID = "6DCC4F942CE944F997596B9EA51A4FEB";
  private static final String US_WEST_USER_ID = "FAE4C20A0452478186993672941DB325";

  private static final String DATE = Order.PROPERTY_SCHEDULEDDELIVERYDATE;
  private static final String AMOUNT = Order.PROPERTY_FREIGHTAMOUNT;
  private static final String REFERENCE = Order.PROPERTY_INVOICEADDRESS;

  private Tab headerTab;

  @Before
  public void loadTab() throws SQLException {
    setTestUserContext();
    OBContext.setAdminMode(true);
    try {
      headerTab = OBDal.getInstance().get(Tab.class, SALES_ORDER_HEADER_TAB_ID);
    } finally {
      OBContext.restorePreviousMode();
    }
    assertNotNull("the sample data has the Sales Order header tab", headerTab);
    assertHoldsAllThree(TEST_ORDER_ID);
  }

  @After
  public void rollBack() {
    OBDal.getInstance().rollbackAndClose();
  }

  /** An amount, a date and a reference that hold a value are each refused, by name. */
  @Test
  public void testEachStoredValueIsRefusedWhenClearedAlone() throws Exception {
    for (String field : new String[] { AMOUNT, DATE, REFERENCE }) {
      assertCleared(TEST_ORDER_ID, names(field), field);
    }
  }

  /** Cleared together, all three are named. */
  @Test
  public void testStoredValuesClearedTogetherAreAllNamed() throws Exception {
    assertCleared(TEST_ORDER_ID, names(AMOUNT, DATE, REFERENCE), AMOUNT, DATE, REFERENCE);
  }

  /** A field that is already NULL can be sent back empty; the ones with a value are still named. */
  @Test
  public void testStoredNullSentBackEmptyIsAccepted() throws Exception {
    unprocessAndRun("UPDATE c_order SET freightamt = NULL WHERE c_order_id = ?");

    assertCleared(TEST_ORDER_ID, names(), AMOUNT);
    assertCleared(TEST_ORDER_ID, names(DATE, REFERENCE), AMOUNT, DATE, REFERENCE);

    run("UPDATE c_order SET datepromised = NULL, billto_id = NULL WHERE c_order_id = ?");

    assertCleared(TEST_ORDER_ID, names(), AMOUNT, DATE, REFERENCE);
  }

  /** Values blanked on the session's object, not flushed, do not hide what the record holds. */
  @Test
  public void testUnflushedClearingDoesNotHideTheStoredValueAndNothingIsFlushed()
      throws Exception {
    Order order = loadOrder();
    order.setFreightAmount(null);
    order.setScheduledDeliveryDate(null);

    assertCleared(TEST_ORDER_ID, names(AMOUNT, DATE), AMOUNT, DATE);

    assertTrue("the change is still pending", OBDal.getInstance().getSession().isDirty());
    assertHoldsAllThree(TEST_ORDER_ID);
  }

  /** A value put on the session's object, not flushed, is not taken for a stored one. */
  @Test
  public void testUnflushedValueIsNotTakenForAStoredOneAndNothingIsFlushed() throws Exception {
    unprocessAndRun("UPDATE c_order SET freightamt = NULL WHERE c_order_id = ?");
    Order order = loadOrder();
    order.setFreightAmount(new BigDecimal("999"));

    assertCleared(TEST_ORDER_ID, names(), AMOUNT);

    assertTrue("the change is still pending", OBDal.getInstance().getSession().isDirty());
    assertNull(storedValue("freightamt", TEST_ORDER_ID));
  }

  /** A record of another client is not reported to a user that cannot read it. */
  @Test
  public void testRecordOfAnUnreadableClientIsNotReported() throws Exception {
    String foreignOrderId = queryString("SELECT c_order_id FROM c_order WHERE ad_client_id = ?"
        + " AND freightamt IS NOT NULL AND datepromised IS NOT NULL AND billto_id IS NOT NULL"
        + " ORDER BY c_order_id LIMIT 1", QA_TEST_CLIENT_ID);
    assertNotNull("the sample data has a complete order of the QA Testing client", foreignOrderId);

    assertCleared(foreignOrderId, names(), AMOUNT, DATE, REFERENCE);

    // Control: the same record is reported to its own client, so the silence was the filter.
    setQAAdminContext();
    assertCleared(foreignOrderId, names(AMOUNT, DATE, REFERENCE), AMOUNT, DATE, REFERENCE);
  }

  /** Same client, but an organization outside the role's access: not reported either. */
  @Test
  public void testRecordOfAnUnreadableOrganizationIsNotReported() throws Exception {
    OBContext.setOBContext(US_WEST_USER_ID, US_WEST_ROLE_ID, TEST_CLIENT_ID, TEST_US_ORG_ID);
    String orderOrg = queryString("SELECT ad_org_id FROM c_order WHERE c_order_id = ?",
        TEST_ORDER_ID);
    assertTrue("the order's organization must be out of this role's reach",
        !Arrays.asList(OBContext.getOBContext().getReadableOrganizations()).contains(orderOrg));

    assertCleared(TEST_ORDER_ID, names(), AMOUNT, DATE, REFERENCE);
  }

  // ── helpers ────────────────────────────────────────────────────────────

  private static Set<String> names(String... fields) {
    return new HashSet<>(Arrays.asList(fields));
  }

  /** Sends {@code sentEmpty} as null on an update of the order and compares the refused names. */
  private void assertCleared(String orderId, Set<String> expected, String... sentEmpty)
      throws JSONException {
    JSONObject body = new JSONObject();
    for (String field : sentEmpty) {
      body.put(field, JSONObject.NULL);
    }
    NeoContext context = NeoContext.builder()
        .httpMethod("PATCH")
        .recordId(orderId)
        .adTab(headerTab)
        .requestBody(body)
        .build();
    NeoMandatoryFieldValidator.rememberFieldsSentEmpty(context);
    // The keys are already DAL property names, so the filter maps each to itself.
    NeoFieldFilter filter = mock(NeoFieldFilter.class);
    when(filter.resolveWritablePropName(anyString())).thenAnswer(inv -> inv.getArgument(0));

    OBContext.setAdminMode(true);
    try {
      List<String> cleared = NeoMandatoryFieldValidator.findClearedMandatoryFields(context, body,
          filter);
      assertEquals(expected, new HashSet<>(cleared));
      assertEquals("no name is reported twice", expected.size(), cleared.size());
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private Order loadOrder() {
    Order order = OBDal.getInstance().get(Order.class, TEST_ORDER_ID);
    assertNotNull(order);
    return order;
  }

  private void unprocessAndRun(String sql) throws SQLException {
    run("UPDATE c_order SET processed = 'N' WHERE c_order_id = ?");
    run(sql);
  }

  private void run(String sql) throws SQLException {
    try (PreparedStatement ps = OBDal.getInstance().getConnection().prepareStatement(sql)) {
      ps.setString(1, TEST_ORDER_ID);
      assertEquals(1, ps.executeUpdate());
    }
  }

  private static void assertHoldsAllThree(String orderId) throws SQLException {
    for (String column : new String[] { "freightamt", "datepromised", "billto_id" }) {
      assertNotNull(column + " of the order", storedValue(column, orderId));
    }
  }

  /** What the transaction holds in the table, read without flushing the session. */
  private static String storedValue(String column, String orderId) throws SQLException {
    return queryString("SELECT " + column + " FROM c_order WHERE c_order_id = ?", orderId);
  }

  private static String queryString(String sql, String parameter) throws SQLException {
    Connection connection = OBDal.getInstance().getConnection(false);
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, parameter);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }
}
