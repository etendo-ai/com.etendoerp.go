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

package com.etendoerp.go.schemaforge.ocr;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

import org.hibernate.Session;
import org.hibernate.jdbc.ReturningWork;
import org.mockito.MockedStatic;
import org.openbravo.dal.service.OBDal;

/**
 * A scripted database for {@link PaymentMethodResolver}: the pool of payment methods, the last
 * confirmed invoices' methods and the vendor card are what a test configures, behind the
 * {@code OBDal.getInstance().getSession().doReturningWork(...)} the resolver reads them through.
 * Which methods the pool holds (active, payout, client) is the SQL's business and is covered by the
 * integration test; here the pool is taken as given. Test support, not a test: close it.
 */
public final class PaymentMethodPoolFake implements AutoCloseable {
  private final List<String[]> methods = new ArrayList<>();
  private final List<String> history = new ArrayList<>();
  private String card;
  private final MockedStatic<OBDal> dalStatic;
  private final OBDal dal;
  /** The SQL texts the resolver prepared, in order. */
  public final List<String> prepared = new ArrayList<>();

  /** Opens the static mock of {@code OBDal}; close it (try-with-resources). */
  public PaymentMethodPoolFake() {
    dal = mock(OBDal.class);
    Session session = mock(Session.class);
    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);
    when(dal.getSession()).thenReturn(session);
    script(session);
  }

  private PaymentMethodPoolFake(Session session) {
    dal = null;
    dalStatic = null;
    script(session);
  }

  /**
   * Scripts the pool behind a session a test already owns (its {@code OBDal} is already mocked):
   * only {@code doReturningWork} is stubbed. Nothing to close.
   *
   * @param session the mocked session the test's {@code OBDal} answers
   * @return the fake
   */
  public static PaymentMethodPoolFake onSession(Session session) {
    return new PaymentMethodPoolFake(session);
  }

  private final Connection connection = mock(Connection.class);

  /**
   * Whether a unit of work belongs to the payment method resolver (a lambda is named after its
   * declaring class), for a test whose session also serves other lookups.
   *
   * @param work the work handed to {@code doReturningWork}
   * @return whether {@link #run} should answer it
   */
  public static boolean isResolverWork(Object work) {
    return work.getClass().getName().contains("PaymentMethodResolver");
  }

  /** Executes a unit of work against the scripted pool. */
  public Object run(ReturningWork<?> work) throws java.sql.SQLException {
    return work.execute(connection);
  }

  /**
   * A pool for a test that routes the session itself: nothing is stubbed, answer the resolver's
   * work with {@link #run}.
   *
   * @return the fake
   */
  public static PaymentMethodPoolFake detached() {
    return new PaymentMethodPoolFake((Session) null);
  }

  private void script(Session session) {
    if (session != null) {
      when(session.doReturningWork(any())).thenAnswer(invocation ->
          ((ReturningWork<?>) invocation.getArgument(0)).execute(connection));
    }
    try {
      when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
        String sql = invocation.getArgument(0);
        prepared.add(sql);
        return statement(sql);
      });
    } catch (java.sql.SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The mocked {@code OBDal} instance, for stubbing {@code get} and {@code save}. */
  public OBDal dal() {
    return dal;
  }

  /** Adds a selectable method; pool order is call order. */
  public PaymentMethodPoolFake method(String id, String name) {
    methods.add(new String[] { id, name });
    return this;
  }

  /** Empties the pool (a method deactivated since the test began). */
  public PaymentMethodPoolFake clearMethods() {
    methods.clear();
    return this;
  }

  /** Sets the methods of the last confirmed purchase invoices, newest first (null = no method). */
  public PaymentMethodPoolFake history(String... ids) {
    history.clear();
    history.addAll(java.util.Arrays.asList(ids));
    return this;
  }

  /** Sets the vendor card method ({@code PO_Paymentmethod_ID}). */
  public PaymentMethodPoolFake card(String id) {
    card = id;
    return this;
  }

  private PreparedStatement statement(String sql) throws java.sql.SQLException {
    PreparedStatement statement = mock(PreparedStatement.class);
    ResultSet result = mock(ResultSet.class);
    when(statement.executeQuery()).thenReturn(result);
    if (sql.contains("fin_paymentmethod m")) {
      rows(result, List.copyOf(methods), 2);
    } else if (sql.contains("from c_invoice")) {
      List<String[]> rows = history.stream().map(id -> new String[] { id }).toList();
      rows(result, rows, 1);
    } else {
      rows(result, card == null ? List.of() : List.<String[]>of(new String[] { card }), 1);
    }
    return statement;
  }

  private static void rows(ResultSet result, List<String[]> rows, int columns)
      throws java.sql.SQLException {
    int[] cursor = { 0 };
    when(result.next()).thenAnswer(invocation -> cursor[0]++ < rows.size());
    for (int column = 1; column <= columns; column++) {
      int index = column - 1;
      when(result.getString(column)).thenAnswer(invocation ->
          rows.get(cursor[0] - 1)[index]);
    }
  }

  @Override
  public void close() {
    if (dalStatic != null) {
      dalStatic.close();
    }
  }
}
