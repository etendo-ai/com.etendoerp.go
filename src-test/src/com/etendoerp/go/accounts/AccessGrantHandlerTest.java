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

package com.etendoerp.go.accounts;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.sql.Timestamp;
import java.util.Date;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.client.kernel.event.EntityNewEvent;
import org.openbravo.client.kernel.event.EntityUpdateEvent;
import org.openbravo.dal.core.TriggerHandler;
import org.openbravo.erpCommon.utility.OBMessageUtils;

import com.etendoerp.go.schemaforge.data.Account;
import com.etendoerp.go.schemaforge.data.EnvAccessGrant;
import com.etendoerp.go.schemaforge.data.GrantableEnvironmentView;

/**
 * Classic saves of an extended access ({@code ETGO_ENV_ACCESS_GRANT}): every rule of
 * {@link AccessGrantService#refusalOf} refuses the save with its message, and an untouched date is
 * not checked against today.
 *
 * @covers com.etendoerp.go.accounts.AccessGrantHandler
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AccessGrantHandlerTest {

  private static final Date DECEMBER_31 = new Date(1_798_675_200_000L);
  private static final String CLIENT_ID = "C1";

  private final AccessGrantService rules = mock(AccessGrantService.class);
  private final AccessGrantHandler handler = new AccessGrantHandler(rules);

  private MockedStatic<ModelProvider> mockedModelProvider;
  private MockedStatic<TriggerHandler> mockedTriggerHandler;
  private MockedStatic<OBMessageUtils> mockedMessageUtils;

  private Entity grantEntity;
  private Property environment;
  private Property until;
  private Property active;

  @BeforeEach
  void setUp() throws Exception {
    Field entities = AccessGrantHandler.class.getDeclaredField("entities");
    entities.setAccessible(true);
    entities.set(null, null);

    grantEntity = mock(Entity.class);
    environment = property(EnvAccessGrant.PROPERTY_ENVIRONMENTCLIENT);
    until = property(EnvAccessGrant.PROPERTY_GRANTEDUNTIL);
    active = property(EnvAccessGrant.PROPERTY_ACTIVE);
    ModelProvider modelProvider = mock(ModelProvider.class);
    when(modelProvider.getEntity(EnvAccessGrant.ENTITY_NAME)).thenReturn(grantEntity);
    mockedModelProvider = mockStatic(ModelProvider.class);
    mockedModelProvider.when(ModelProvider::getInstance).thenReturn(modelProvider);

    TriggerHandler triggerHandler = mock(TriggerHandler.class);
    when(triggerHandler.isDisabled()).thenReturn(false);
    mockedTriggerHandler = mockStatic(TriggerHandler.class);
    mockedTriggerHandler.when(TriggerHandler::getInstance).thenReturn(triggerHandler);

    mockedMessageUtils = mockStatic(OBMessageUtils.class);
    mockedMessageUtils.when(() -> OBMessageUtils.messageBD(anyString()))
        .thenAnswer(call -> call.getArgument(0));
  }

  @AfterEach
  void tearDown() {
    mockedModelProvider.close();
    mockedTriggerHandler.close();
    mockedMessageUtils.close();
  }

  private Property property(String name) {
    Property property = mock(Property.class);
    when(grantEntity.getProperty(name)).thenReturn(property);
    return property;
  }

  @Test
  void aValidNewGrantIsChecked() {
    EntityNewEvent event = newEvent(CLIENT_ID);

    assertDoesNotThrow(() -> handler.onSave(event));

    ArgumentCaptor<AccessGrantService.Grant> grant =
        ArgumentCaptor.forClass(AccessGrantService.Grant.class);
    verify(rules).refusalOf(any(), grant.capture());
    assertEquals(CLIENT_ID, grant.getValue().clientId());
    assertTrue(grant.getValue().dateChanged());
    assertTrue(grant.getValue().active());
  }

  @Test
  void aNewPassHasNoEnvironment() {
    handler.onSave(newEvent(null));

    ArgumentCaptor<AccessGrantService.Grant> grant =
        ArgumentCaptor.forClass(AccessGrantService.Grant.class);
    verify(rules).refusalOf(any(), grant.capture());
    assertNull(grant.getValue().clientId());
  }

  @Test
  void aBrokenRuleRefusesTheSaveWithItsMessage() {
    when(rules.refusalOf(any(), any())).thenReturn(AccessGrantService.MSG_DOMAIN_NOT_ALLOWED);

    OBException error = assertThrows(OBException.class,
        () -> handler.onSave(newEvent(CLIENT_ID)));

    assertEquals(AccessGrantService.MSG_DOMAIN_NOT_ALLOWED, error.getMessage());
  }

  @Test
  void anUntouchedDateIsNotCheckedAgainstToday() {
    handler.onUpdate(updateEvent(new Timestamp(DECEMBER_31.getTime()), DECEMBER_31));

    ArgumentCaptor<AccessGrantService.Grant> grant =
        ArgumentCaptor.forClass(AccessGrantService.Grant.class);
    verify(rules).refusalOf(any(), grant.capture());
    assertFalse(grant.getValue().dateChanged());
  }

  @Test
  void aMovedDateIsChecked() {
    handler.onUpdate(updateEvent(new Date(0), DECEMBER_31));

    ArgumentCaptor<AccessGrantService.Grant> grant =
        ArgumentCaptor.forClass(AccessGrantService.Grant.class);
    verify(rules).refusalOf(any(), grant.capture());
    assertTrue(grant.getValue().dateChanged());
  }

  @Test
  void nothingIsCheckedWhileTriggersAreDisabled() {
    TriggerHandler disabled = mock(TriggerHandler.class);
    when(disabled.isDisabled()).thenReturn(true);
    mockedTriggerHandler.when(TriggerHandler::getInstance).thenReturn(disabled);

    handler.onSave(newEvent(CLIENT_ID));

    verify(rules, never()).refusalOf(any(), any());
  }

  private EnvAccessGrant grant() {
    Account account = mock(Account.class);
    EnvAccessGrant grant = mock(EnvAccessGrant.class);
    when(grant.getEntity()).thenReturn(grantEntity);
    when(grant.getId()).thenReturn("G1");
    when(grant.getAccount()).thenReturn(account);
    return grant;
  }

  private static GrantableEnvironmentView view(String clientId) {
    if (clientId == null) {
      return null;
    }
    GrantableEnvironmentView view = mock(GrantableEnvironmentView.class);
    when(view.getId()).thenReturn(clientId);
    return view;
  }

  private EntityNewEvent newEvent(String clientId) {
    EnvAccessGrant grant = grant();
    GrantableEnvironmentView view = view(clientId);
    EntityNewEvent event = mock(EntityNewEvent.class);
    when(event.getTargetInstance()).thenReturn(grant);
    when(event.getCurrentState(environment)).thenReturn(view);
    when(event.getCurrentState(until)).thenReturn(DECEMBER_31);
    when(event.getCurrentState(active)).thenReturn(Boolean.TRUE);
    return event;
  }

  private EntityUpdateEvent updateEvent(Date previous, Date current) {
    EnvAccessGrant grant = grant();
    GrantableEnvironmentView view = view(CLIENT_ID);
    EntityUpdateEvent event = mock(EntityUpdateEvent.class);
    when(event.getTargetInstance()).thenReturn(grant);
    when(event.getCurrentState(environment)).thenReturn(view);
    when(event.getPreviousState(until)).thenReturn(previous);
    when(event.getCurrentState(until)).thenReturn(current);
    when(event.getCurrentState(active)).thenReturn(Boolean.TRUE);
    return event;
  }
}
