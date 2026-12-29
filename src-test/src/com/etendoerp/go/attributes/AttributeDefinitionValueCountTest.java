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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.FlushMode;
import org.hibernate.Session;
import org.hibernate.query.Query;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.schemaforge.NeoResponse;

/**
 * {@code valueCount} of a custom field definition read: how many value rows the definition has in its own client, zero
 * for an unused one, and nothing touched when there is nothing to count.
 *
 * @covers com.etendoerp.go.attributes.AttributeDefinitionValueCount
 */
public class AttributeDefinitionValueCountTest {

  private MockedStatic<OBDal> dalStatic;
  private Query<Object[]> query;
  private Session session;

  @Before
  @SuppressWarnings("unchecked")
  public void wire() {
    query = mock(Query.class);
    session = mock(Session.class);
    when(session.createQuery(anyString(), any(Class.class))).thenReturn(query);
    OBDal dal = mock(OBDal.class);
    when(dal.getSession()).thenReturn(session);
    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);
  }

  @After
  public void release() {
    dalStatic.close();
  }

  private static NeoResponse rows(JSONObject... rows) throws Exception {
    JSONArray data = new JSONArray();
    for (JSONObject row : rows) {
      data.put(row);
    }
    return NeoResponse.ok(new JSONObject().put("response", new JSONObject().put("status", 0).put("data", data)));
  }

  private static JSONObject row(String id) throws Exception {
    return new JSONObject().put("id", id);
  }

  private static JSONObject first(NeoResponse response, int index) throws Exception {
    return response.getBody().getJSONObject("response").getJSONArray("data").getJSONObject(index);
  }

  @Test
  public void everyRowGetsItsCountAndAnUnusedDefinitionGetsZero() throws Exception {
    when(query.list()).thenReturn(java.util.Collections.singletonList(new Object[] { "USED", 3L }));
    NeoResponse response = rows(row("USED"), row("UNUSED"));

    NeoResponse result = AttributeDefinitionValueCount.attach(response);

    assertSame(response, result);
    assertEquals(3L, first(result, 0).getLong(AttributeDefinitionValueCount.KEY));
    assertEquals(0L, first(result, 1).getLong(AttributeDefinitionValueCount.KEY));
  }

  @Test
  public void aSingleQueryCountsThePageAndIsBoundToItsIds() throws Exception {
    when(query.list()).thenReturn(List.of());

    AttributeDefinitionValueCount.attach(rows(row("A"), row("B")));

    verify(session).createQuery(anyString(), any(Class.class));
    verify(query).setParameterList("definitions", List.of("A", "B"));
  }

  @Test
  public void aValueOfAnotherClientIsNotCounted() throws Exception {
    when(query.list()).thenReturn(List.of());
    AttributeDefinitionValueCount.attach(rows(row("A")));

    org.mockito.ArgumentCaptor<String> hql = org.mockito.ArgumentCaptor.forClass(String.class);
    verify(session).createQuery(hql.capture(), any(Class.class));
    assertEquals(true, hql.getValue().contains("v.client.id = v.attributeDefinition.client.id"));
  }

  @Test
  public void theCountDoesNotFlushPendingWrites() throws Exception {
    when(query.list()).thenReturn(List.of());

    AttributeDefinitionValueCount.attach(rows(row("A")));

    verify(query).setHibernateFlushMode(FlushMode.MANUAL);
  }

  @Test
  public void aResponseWithoutRowsIsReturnedUnchangedWithoutQuerying() throws Exception {
    NeoResponse empty = rows();
    NeoResponse noBody = NeoResponse.ok(new JSONObject());

    assertSame(empty, AttributeDefinitionValueCount.attach(empty));
    assertSame(noBody, AttributeDefinitionValueCount.attach(noBody));
    assertNull(AttributeDefinitionValueCount.attach(null));
    verify(session, never()).createQuery(anyString(), any(Class.class));
  }

  @Test
  public void aRowWithoutAnIdIsLeftWithoutACountAndDoesNotQuery() throws Exception {
    NeoResponse response = rows(new JSONObject().put("name", "x"));

    AttributeDefinitionValueCount.attach(response);

    assertFalse(first(response, 0).has(AttributeDefinitionValueCount.KEY));
    verify(session, never()).createQuery(anyString(), any(Class.class));
  }

  @Test
  public void countsOfNoDefinitionsIsEmptyWithoutQuerying() {
    Map<String, Long> counts = AttributeDefinitionValueCount.counts(List.of());

    assertEquals(Map.of(), counts);
    verify(session, never()).createQuery(anyString(), any(Class.class));
    verify(query, never()).setParameterList(anyString(), anyList());
  }

  @Test
  public void countsAreReadAsLongsByDefinitionId() {
    when(query.list()).thenReturn(List.of(new Object[] { "A", 2L }, new Object[] { "B", 5 }));

    assertEquals(Map.of("A", 2L, "B", 5L), AttributeDefinitionValueCount.counts(List.of("A", "B", "C")));
  }
}

