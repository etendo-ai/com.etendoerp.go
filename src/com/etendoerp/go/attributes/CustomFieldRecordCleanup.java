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

import java.util.LinkedHashSet;
import java.util.Set;

import javax.enterprise.event.Observes;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hibernate.FlushMode;
import org.hibernate.query.Query;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.base.structure.ClientEnabled;
import org.openbravo.client.kernel.event.EntityDeleteEvent;
import org.openbravo.client.kernel.event.EntityPersistenceEventObserver;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * Deletes the custom-field values of a record when the record is deleted (ETP-6588). {@code RECORD_ID} has no foreign
 * key, so without this a deleted record leaves its values behind as orphans.
 *
 * <p>Generic by construction: it observes the DAL entities of the header tables of every window that accepts custom
 * fields ({@link CustomFieldTargets}), resolved from metadata, and names none. It runs inside the delete's own
 * transaction, so a delete that fails or rolls back keeps the values. Only the deleted record's client is touched,
 * and only values of definitions on the record's table: ids of another table never match.</p>
 *
 * <p>It is not behind the {@code custom-fields} flag: cleaning up is data integrity, and gating it would leave
 * orphans behind exactly while the flag is off. A record deleted without the DAL (raw SQL in a process) does not fire
 * it.</p>
 */
public class CustomFieldRecordCleanup extends EntityPersistenceEventObserver {

  private static final Logger log = LogManager.getLogger(CustomFieldRecordCleanup.class);

  private static volatile Entity[] entities;

  /** Whether the empty-resolution warning was already logged; reset once tables are found. */
  private static volatile boolean warnedEmpty;

  @Override
  protected Entity[] getObservedEntities() {
    return observedEntities();
  }

  /**
   * The DAL entities of the header tables of the windows that accept custom fields, resolved from metadata on first
   * use and cached for every instance. A table shared by several windows ({@code C_Order}) appears once. An empty
   * result is not cached (a fresh install pushes its specs later), so cleanup starts as soon as they exist.
   */
  private static Entity[] observedEntities() {
    Entity[] cached = entities;
    if (cached != null) {
      return cached;
    }
    try {
      cached = resolveEntities();
      if (cached.length == 0) {
        if (!warnedEmpty) {
          warnedEmpty = true;
          log.warn("No table accepts custom fields yet: deleting a record does not delete custom field values until"
              + " the custom-field windows are configured");
        }
        return cached;
      }
      warnedEmpty = false;
      entities = cached;
      return cached;
    } catch (RuntimeException e) {
      // Every entity event of the system asks; a failed resolution must never fail an unrelated write. Not cached,
      // so the next event retries.
      log.error("Could not resolve the tables whose records carry custom fields", e);
      return new Entity[0];
    }
  }

  /**
   * Resolves the header tables with one scalar query: the first event that asks may be raised in the middle of a
   * flush, where loading entities into the session is not safe, so no entity is loaded.
   */
  private static Entity[] resolveEntities() {
    Set<Entity> result = new LinkedHashSet<>();
    OBContext.setAdminMode(true);
    try {
      Query<Object[]> query = OBDal.getInstance().getSession().createQuery(
          "select s." + SFSpec.PROPERTY_NAME + ", e." + SFEntity.PROPERTY_NAME + ", e." + SFEntity.PROPERTY_ADTAB
              + ".table.id from " + SFEntity.ENTITY_NAME + " e join e." + SFEntity.PROPERTY_ETGOSFSPEC + " s"
              + " where s." + SFSpec.PROPERTY_NAME + " in (:specs) and s." + SFSpec.PROPERTY_ISACTIVE + " = true"
              + " and e." + SFEntity.PROPERTY_ISACTIVE + " = true",
          Object[].class);
      query.setParameterList("specs", CustomFieldTargets.HEADER_ENTITY_BY_SPEC.keySet());
      query.setHibernateFlushMode(FlushMode.MANUAL);
      for (Object[] row : query.list()) {
        if (row[1].equals(CustomFieldTargets.HEADER_ENTITY_BY_SPEC.get(row[0]))) {
          Entity entity = ModelProvider.getInstance().getEntityByTableId((String) row[2]);
          if (entity != null) {
            result.add(entity);
          }
        }
      }
    } finally {
      OBContext.restorePreviousMode();
    }
    return result.toArray(new Entity[0]);
  }

  /**
   * Deletes the custom-field values of the deleted record, in the delete's transaction.
   *
   * @param event the delete of a record of an observed entity
   */
  public void onDelete(@Observes EntityDeleteEvent event) {
    if (!isValidEvent(event)) {
      return;
    }
    BaseOBObject deleted = (BaseOBObject) event.getTargetInstance();
    if (!(deleted instanceof ClientEnabled)) {
      return; // values are scoped by client: a table without one cannot carry them
    }
    deleteValues(deleted.getId().toString(), ((ClientEnabled) deleted).getClient().getId(),
        deleted.getEntity().getTableId());
  }

  /**
   * Deletes the values of one record.
   *
   * @param recordId the record id
   * @param clientId the record's client; only its values are deleted
   * @param tableId  the record's AD table; only values of definitions on this table are deleted
   * @return the number of value rows deleted
   */
  static int deleteValues(String recordId, String clientId, String tableId) {
    Query<?> delete = OBDal.getInstance().getSession().createQuery(
        "delete from ETGO_Attr_Record_Value v where v.recordId = :record and v.client.id = :client"
            + " and v.attributeDefinition.id in (select d.id from ETGO_AttrDef d where d."
            + ETGOAttrDef.PROPERTY_TABLE + ".id = :table)");
    delete.setParameter("record", recordId);
    delete.setParameter("client", clientId);
    delete.setParameter("table", tableId);
    delete.setHibernateFlushMode(FlushMode.MANUAL); // runs inside the delete event: must not trigger a flush
    return delete.executeUpdate();
  }
}
