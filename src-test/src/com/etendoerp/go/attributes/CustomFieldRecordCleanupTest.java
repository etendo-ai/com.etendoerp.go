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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.lang.reflect.Field;
import java.util.List;

import org.hibernate.FlushMode;
import org.hibernate.Session;
import org.hibernate.query.Query;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.base.structure.ClientEnabled;
import org.openbravo.client.kernel.event.EntityDeleteEvent;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.core.TriggerHandler;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;

/**
 * Deleting a record of an observed entity deletes only its custom field values (its client, its table); the observed
 * entities are the header tables of the allowlist, resolved once, and a failed resolution is not cached and never
 * fails the unrelated write that asked.
 *
 * @covers com.etendoerp.go.attributes.CustomFieldRecordCleanup
 */
public class CustomFieldRecordCleanupTest {

  private static final String RECORD_ID = "RRRRRRRRRRRRRRRRRRRRRRRRRRRRRRRR";
  private static final String CLIENT_ID = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
  private static final String TABLE_ID = "259";

  private final CustomFieldRecordCleanup cleanup = new CustomFieldRecordCleanup();
  private final Entity orderEntity = mock(Entity.class);
  private final Entity productEntity = mock(Entity.class);
  private final Session session = mock(Session.class);
  private final Query<Object[]> resolveQuery = mockQuery();
  private final Query<?> deleteQuery = mock(Query.class);

  private MockedStatic<OBDal> dalStatic;
  private MockedStatic<OBContext> contextStatic;
  private MockedStatic<ModelProvider> modelProvider;
  private MockedStatic<TriggerHandler> triggerHandler;
  private TriggerHandler triggers;
  private ModelProvider provider;

  @SuppressWarnings("unchecked")
  private static <T> Query<T> mockQuery() {
    return mock(Query.class);
  }

  @Before
  @SuppressWarnings("unchecked")
  public void wire() throws Exception {
    cache(null);
    when(session.createQuery(anyString(), any(Class.class))).thenReturn((Query) resolveQuery);
    when(session.createQuery(anyString())).thenReturn((Query) deleteQuery);
    OBDal dal = mock(OBDal.class);
    when(dal.getSession()).thenReturn(session);
    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);
    contextStatic = mockStatic(OBContext.class);

    provider = mock(ModelProvider.class);
    when(provider.getEntityByTableId("259")).thenReturn(orderEntity);
    when(provider.getEntityByTableId("208")).thenReturn(productEntity);
    modelProvider = mockStatic(ModelProvider.class);
    modelProvider.when(ModelProvider::getInstance).thenReturn(provider);

    triggers = mock(TriggerHandler.class);
    triggerHandler = mockStatic(TriggerHandler.class);
    triggerHandler.when(TriggerHandler::getInstance).thenReturn(triggers);
  }

  @After
  public void release() throws Exception {
    dalStatic.close();
    contextStatic.close();
    modelProvider.close();
    triggerHandler.close();
    cache(null);
    warnedEmpty(false);
  }

  private static void cache(Entity[] value) throws Exception {
    Field field = CustomFieldRecordCleanup.class.getDeclaredField("entities");
    field.setAccessible(true);
    field.set(null, value);
  }

  private static List<Object[]> rows(Object[]... rows) {
    return java.util.Arrays.asList(rows);
  }

  private static boolean warnedEmpty() throws Exception {
    Field field = CustomFieldRecordCleanup.class.getDeclaredField("warnedEmpty");
    field.setAccessible(true);
    return field.getBoolean(null);
  }

  private static void warnedEmpty(boolean value) throws Exception {
    Field field = CustomFieldRecordCleanup.class.getDeclaredField("warnedEmpty");
    field.setAccessible(true);
    field.setBoolean(null, value);
  }

  private static Object[] row(String spec, String entity, String tableId) {
    return new Object[] { spec, entity, tableId };
  }

  private BaseOBObject recordOf(Entity entity) {
    BaseOBObject record = mock(BaseOBObject.class, withSettings().extraInterfaces(ClientEnabled.class));
    Client client = mock(Client.class);
    when(client.getId()).thenReturn(CLIENT_ID);
    when(((ClientEnabled) record).getClient()).thenReturn(client);
    when(record.getId()).thenReturn(RECORD_ID);
    when(record.getEntity()).thenReturn(entity);
    when(entity.getTableId()).thenReturn(TABLE_ID);
    return record;
  }

  private EntityDeleteEvent deleteOf(BaseOBObject record) {
    EntityDeleteEvent event = mock(EntityDeleteEvent.class);
    when(event.getTargetInstance()).thenReturn(record);
    return event;
  }

  // --- the observed entities -------------------------------------------------------------------

  @Test
  public void aTableSharedByTwoWindowsIsObservedOnce() {
    when(resolveQuery.list()).thenReturn(rows(row("sales-order", "header", "259"),
        row("purchase-order", "header", "259"), row("product", "product", "208")));

    Entity[] observed = cleanup.getObservedEntities();

    assertArrayEquals(new Entity[] { orderEntity, productEntity }, observed);
  }

  @Test
  public void onlyTheHeaderEntityOfEachWindowIsObserved() {
    when(resolveQuery.list()).thenReturn(rows(row("sales-order", "lines", "260"), row("sales-order", "header", "259")));
    when(provider.getEntityByTableId("260")).thenReturn(mock(Entity.class));

    assertArrayEquals(new Entity[] { orderEntity }, cleanup.getObservedEntities());
  }

  @Test
  public void aTableThatMapsToNoEntityIsSkipped() {
    when(resolveQuery.list()).thenReturn(rows(row("product", "product", "999")));

    assertEquals(0, cleanup.getObservedEntities().length);
  }

  @Test
  public void theLookupIsLimitedToTheAllowlistRunsInAdminModeAndNeverFlushes() {
    when(resolveQuery.list()).thenReturn(List.of());

    cleanup.getObservedEntities();

    verify(resolveQuery).setParameterList("specs", CustomFieldTargets.HEADER_ENTITY_BY_SPEC.keySet());
    verify(resolveQuery).setHibernateFlushMode(FlushMode.MANUAL);
    contextStatic.verify(() -> OBContext.setAdminMode(true));
    contextStatic.verify(OBContext::restorePreviousMode);
  }

  @Test
  public void anEmptyResolutionIsNotCachedAndIsResolvedAgainOnTheNextEvent() throws Exception {
    when(resolveQuery.list()).thenReturn(List.of()).thenReturn(List.of())
        .thenReturn(rows(row("sales-order", "header", "259")));

    assertEquals(0, cleanup.getObservedEntities().length);
    assertEquals(0, cleanup.getObservedEntities().length);
    assertArrayEquals("the tables exist now: cleanup starts", new Entity[] { orderEntity },
        cleanup.getObservedEntities());

    verify(session, times(3)).createQuery(anyString(), any(Class.class));
    assertSame("cached from here on", cleanup.getObservedEntities(), cleanup.getObservedEntities());
    verify(session, times(3)).createQuery(anyString(), any(Class.class));
  }

  @Test
  public void theEmptyWarningIsRaisedOnceAndResetsWhenTablesAreFound() throws Exception {
    when(resolveQuery.list()).thenReturn(List.of()).thenReturn(List.of())
        .thenReturn(rows(row("sales-order", "header", "259")));

    assertFalse(warnedEmpty());
    cleanup.getObservedEntities();
    assertTrue("warned after the first empty resolution", warnedEmpty());
    cleanup.getObservedEntities();
    assertTrue("still warned, not warned again", warnedEmpty());
    cleanup.getObservedEntities();
    assertFalse("found tables reset the warning", warnedEmpty());
  }

  @Test
  public void theResolutionIsCachedForEveryInstance() {
    when(resolveQuery.list()).thenReturn(rows(row("sales-order", "header", "259")));

    Entity[] first = cleanup.getObservedEntities();
    Entity[] second = new CustomFieldRecordCleanup().getObservedEntities();

    assertSame(first, second);
    verify(session, times(1)).createQuery(anyString(), any(Class.class));
  }

  @Test
  public void aFailedResolutionObservesNothingIsNotCachedAndRestoresAdminMode() {
    when(resolveQuery.list()).thenThrow(new IllegalStateException("db down"))
        .thenReturn(rows(row("sales-order", "header", "259")));

    assertEquals(0, cleanup.getObservedEntities().length);
    contextStatic.verify(OBContext::restorePreviousMode);

    assertArrayEquals("the next event retries", new Entity[] { orderEntity }, cleanup.getObservedEntities());
    verify(session, times(2)).createQuery(anyString(), any(Class.class));
  }

  @Test
  public void aFailedResolutionNeverBreaksTheUnrelatedDelete() {
    when(resolveQuery.list()).thenThrow(new IllegalStateException("db down"));
    BaseOBObject unrelated = recordOf(mock(Entity.class));

    cleanup.onDelete(deleteOf(unrelated));

    verify(session, never()).createQuery(org.mockito.ArgumentMatchers.startsWith("delete"));
  }

  // --- the delete --------------------------------------------------------------------------------

  @Test
  public void deletingAnObservedRecordDeletesItsValuesOfItsClientAndTable() {
    when(resolveQuery.list()).thenReturn(rows(row("sales-order", "header", "259")));

    cleanup.onDelete(deleteOf(recordOf(orderEntity)));

    ArgumentCaptor<String> hql = ArgumentCaptor.forClass(String.class);
    verify(session).createQuery(hql.capture());
    assertEquals(true, hql.getValue().startsWith("delete from ETGO_Attr_Record_Value"));
    verify(deleteQuery).setParameter("record", RECORD_ID);
    verify(deleteQuery).setParameter("client", CLIENT_ID);
    verify(deleteQuery).setParameter("table", TABLE_ID);
    verify(deleteQuery).executeUpdate();
  }

  /** Cleanup is data integrity, not a feature: gating it on the flag would leave orphans exactly while it is off. */
  @Test
  public void valuesAreDeletedEvenWhileTheCustomFieldsFlagIsOff() {
    when(resolveQuery.list()).thenReturn(rows(row("sales-order", "header", "259")));
    when(deleteQuery.executeUpdate()).thenReturn(2);

    try (MockedStatic<CustomFieldsFlag> flag = mockStatic(CustomFieldsFlag.class)) {
      flag.when(CustomFieldsFlag::isEnabled).thenReturn(false);
      flag.when(() -> CustomFieldsFlag.isEnabled(any(), any())).thenReturn(false);

      cleanup.onDelete(deleteOf(recordOf(orderEntity)));
    }

    verify(deleteQuery).setParameter("record", RECORD_ID);
    verify(deleteQuery).executeUpdate();
  }

  @Test
  public void aRecordOfAnEntityThatIsNotObservedKeepsEverythingUntouched() {
    when(resolveQuery.list()).thenReturn(rows(row("sales-order", "header", "259")));

    cleanup.onDelete(deleteOf(recordOf(mock(Entity.class))));

    verify(session, never()).createQuery(anyString());
  }

  @Test
  public void aRecordWithoutAClientIsSkipped() {
    when(resolveQuery.list()).thenReturn(rows(row("sales-order", "header", "259")));
    BaseOBObject withoutClient = mock(BaseOBObject.class);
    when(withoutClient.getEntity()).thenReturn(orderEntity);
    when(withoutClient.getId()).thenReturn(RECORD_ID);

    cleanup.onDelete(deleteOf(withoutClient));

    verify(session, never()).createQuery(anyString());
  }

  @Test
  public void theBulkDeleteNeverTriggersAFlushInsideTheDeleteEvent() {
    CustomFieldRecordCleanup.deleteValues(RECORD_ID, CLIENT_ID, TABLE_ID);

    verify(deleteQuery).setHibernateFlushMode(FlushMode.MANUAL);
  }

  @Test
  public void nothingIsDeletedWhileTriggersAreDisabled() {
    when(resolveQuery.list()).thenReturn(rows(row("sales-order", "header", "259")));
    when(triggers.isDisabled()).thenReturn(true);

    cleanup.onDelete(deleteOf(recordOf(orderEntity)));

    verify(session, never()).createQuery(anyString());
  }

  @Test
  public void deleteValuesAnswersTheNumberOfRowsDeleted() {
    when(deleteQuery.executeUpdate()).thenReturn(4);

    assertEquals(4, CustomFieldRecordCleanup.deleteValues(RECORD_ID, CLIENT_ID, TABLE_ID));
  }

  @Test
  public void theDeleteIsRestrictedToDefinitionsOfTheTable() {
    CustomFieldRecordCleanup.deleteValues(RECORD_ID, CLIENT_ID, TABLE_ID);

    ArgumentCaptor<String> hql = ArgumentCaptor.forClass(String.class);
    verify(session).createQuery(hql.capture());
    assertEquals(true, hql.getValue().contains("v.attributeDefinition.id in (select d.id from ETGO_AttrDef d where d.table.id = :table)"));
    assertEquals(true, hql.getValue().contains("v.client.id = :client"));
    assertEquals(true, hql.getValue().contains("v.recordId = :record"));
  }
}

