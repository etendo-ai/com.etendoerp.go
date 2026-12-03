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

import java.util.Date;

import javax.enterprise.event.Observes;

import org.openbravo.base.exception.OBException;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.client.kernel.event.EntityNewEvent;
import org.openbravo.client.kernel.event.EntityPersistenceEvent;
import org.openbravo.client.kernel.event.EntityPersistenceEventObserver;
import org.openbravo.client.kernel.event.EntityUpdateEvent;
import org.openbravo.erpCommon.utility.OBMessageUtils;

import com.etendoerp.go.payment.AccountDemoExpiry;
import com.etendoerp.go.schemaforge.data.EnvAccessGrant;

/**
 * ETP-6515 — validates an extended access saved from Classic (window <i>Etendo GO
 * Accounts</i>, tab <i>Extended Access</i>) with the same rules as the signup API
 * ({@link AccessGrantService#refusalOf}): internal and verified account, an environment it owns
 * that is productive, no past date, one active grant per environment and one pending pass per
 * account.
 */
public class AccessGrantHandler extends EntityPersistenceEventObserver {

  private static Entity[] entities;

  private final AccessGrantService grants;

  /** CDI constructor. */
  public AccessGrantHandler() {
    this(new AccessGrantService());
  }

  AccessGrantHandler(AccessGrantService grants) {
    this.grants = grants;
  }

  private static Entity[] resolveEntities() {
    if (entities == null) {
      entities = new Entity[] { ModelProvider.getInstance().getEntity(EnvAccessGrant.ENTITY_NAME) };
    }
    return entities;
  }

  @Override
  protected Entity[] getObservedEntities() {
    return resolveEntities();
  }

  /**
   * Validates a new grant.
   *
   * @param event the insert event
   */
  public void onSave(@Observes EntityNewEvent event) {
    if (!isValidEvent(event)) {
      return;
    }
    check(event, true);
  }

  /**
   * Validates an edited grant. A date left as it was is not checked against today, so an expired
   * grant can still be deactivated.
   *
   * @param event the update event
   */
  public void onUpdate(@Observes EntityUpdateEvent event) {
    if (!isValidEvent(event)) {
      return;
    }
    Property until = property(EnvAccessGrant.PROPERTY_GRANTEDUNTIL);
    boolean dateChanged = !AccountDemoExpiryHandler.sameInstant(event.getPreviousState(until),
        event.getCurrentState(until));
    check(event, dateChanged);
  }

  private void check(EntityPersistenceEvent event, boolean dateChanged) {
    EnvAccessGrant grant = (EnvAccessGrant) event.getTargetInstance();
    // The environment is picked through ETGO_Grantable_Env_V, whose id is the AD_Client_ID: the
    // AD_Client selector lists only the clients the role can read, none of the tenants for System.
    BaseOBObject environment = (BaseOBObject) event.getCurrentState(
        property(EnvAccessGrant.PROPERTY_ENVIRONMENTCLIENT));
    Date until = (Date) event.getCurrentState(property(EnvAccessGrant.PROPERTY_GRANTEDUNTIL));
    Boolean active = (Boolean) event.getCurrentState(property(EnvAccessGrant.PROPERTY_ACTIVE));
    String refusal = grants.refusalOf(grant.getAccount(), new AccessGrantService.Grant(
        grant.getId(), environment == null ? null : (String) environment.getId(),
        until == null ? null : AccountDemoExpiry.dateOf(until), dateChanged,
        !Boolean.FALSE.equals(active)));
    if (refusal != null) {
      throw new OBException(OBMessageUtils.messageBD(refusal));
    }
  }


  private static Property property(String name) {
    return resolveEntities()[0].getProperty(name);
  }
}
