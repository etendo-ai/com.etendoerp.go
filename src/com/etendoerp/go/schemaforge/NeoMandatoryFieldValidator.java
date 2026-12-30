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
package com.etendoerp.go.schemaforge;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.FlushMode;
import org.hibernate.criterion.ProjectionList;
import org.hibernate.criterion.Projections;
import org.hibernate.criterion.Restrictions;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Column;
import org.openbravo.model.ad.ui.Tab;

/**
 * Finds the mandatory fields a write would leave without a value: on a create, the ones still empty
 * after default injection; on an update, the ones whose stored value the caller is clearing.
 */
public final class NeoMandatoryFieldValidator {

  private static final Logger log = LogManager.getLogger(NeoMandatoryFieldValidator.class);
  // AD reference IDs: 22=Quantity, 29=Yes/No, 12=Amount, 11=Integer, 20=Number.
  private static final Set<String> SAFE_PRIMITIVE_REFS = Collections.unmodifiableSet(
      new HashSet<>(Arrays.asList("22", "29", "12", "11", "20")));

  /**
   * Request attribute with the body keys ({@code Set<String>}, as spelled by the caller) that
   * arrived empty on an update. Absent when nothing arrived empty.
   */
  static final String ATTR_FIELDS_SENT_EMPTY = "neo.mandatory.fieldsSentEmpty";
  private static final String DATA_WRAPPER = "data";

  private NeoMandatoryFieldValidator() {
  }

  /**
   * Remembers which fields of an update arrived empty ({@code null}, {@code ""} or only spaces).
   * Must run before any customization: a pre-hook edits the same body in place, and a field it
   * blanks is not the caller's.
   *
   * @param context the update context, with the body as the client sent it (possibly wrapped under
   *                {@code data})
   */
  static void rememberFieldsSentEmpty(NeoContext context) {
    JSONObject body = context.getRequestBody();
    if (body == null) {
      return;
    }
    JSONObject wrapped = body.optJSONObject(DATA_WRAPPER);
    JSONObject source = wrapped != null ? wrapped : body;
    Set<String> sentEmpty = new HashSet<>();
    Iterator<?> keys = source.keys();
    while (keys.hasNext()) {
      String key = String.valueOf(keys.next());
      if (isEmptyValue(source.opt(key))) {
        sentEmpty.add(key);
      }
    }
    if (!sentEmpty.isEmpty()) {
      context.setAttribute(ATTR_FIELDS_SENT_EMPTY, sentEmpty);
    }
  }

  /**
   * Finds the mandatory fields an update would clear: the caller sent them empty, they are still
   * empty in the body about to be saved, their AD column is mandatory and the record holds a value
   * for them. An empty value sent over an already empty one clears nothing and is not reported, so
   * a record saved before the column was mandatory can still be edited.
   *
   * <p>Numbers and booleans are checked too: only a create has a server fallback for them.
   *
   * @param context the update context, after {@link #rememberFieldsSentEmpty}
   * @param body    the filtered body about to be saved, keyed by DAL property name
   * @param filter  the entity's field filter, which maps the caller's keys to property names
   * @return the DAL property names being cleared; empty when the update may proceed
   */
  static List<String> findClearedMandatoryFields(NeoContext context, JSONObject body,
      NeoFieldFilter filter) {
    Tab adTab = context.getAdTab();
    if (!(context.getAttribute(ATTR_FIELDS_SENT_EMPTY) instanceof Set<?> sentEmpty)
        || body == null || adTab == null || adTab.getTable() == null) {
      return Collections.emptyList();
    }
    Set<String> stillEmpty = stillEmptyProperties(sentEmpty, body, filter);
    Entity dalEntity = stillEmpty.isEmpty() ? null
        : ModelProvider.getInstance().getEntityByTableId(adTab.getTable().getId());
    if (dalEntity == null) {
      return Collections.emptyList();
    }
    List<Property> candidates = new ArrayList<>();
    for (Column column : adTab.getTable().getADColumnList()) {
      Property property = resolveMandatoryProperty(column, dalEntity);
      if (property != null && !property.isComputedColumn()
          && stillEmpty.contains(property.getName())) {
        candidates.add(property);
      }
    }
    return candidates.isEmpty() ? Collections.emptyList()
        : withStoredValue(dalEntity, context.getRecordId(), candidates);
  }

  /** The DAL names of the fields sent empty that no hook or callout has filled in since. */
  private static Set<String> stillEmptyProperties(Set<?> sentEmpty, JSONObject body,
      NeoFieldFilter filter) {
    Set<String> stillEmpty = new HashSet<>();
    for (Object key : sentEmpty) {
      String propertyName = filter.resolveWritablePropName(String.valueOf(key));
      if (body.has(propertyName) && isMissingValue(body, propertyName)) {
        stillEmpty.add(propertyName);
      }
    }
    return stillEmpty;
  }

  /**
   * The names of the properties the record holds a value for. Reads the columns, not the session's
   * object, which a hook or callout may have changed already, and without flushing such changes.
   * The criteria filters by readable client and organization: a record out of reach yields nothing
   * here and gets its usual answer from the save.
   */
  private static List<String> withStoredValue(Entity dalEntity, String recordId,
      List<Property> properties) {
    ProjectionList columns = Projections.projectionList();
    for (Property property : properties) {
      columns.add(Projections.property(
          property.isPrimitive() ? property.getName() : property.getName() + ".id"));
    }
    OBCriteria<BaseOBObject> criteria = OBDal.getInstance().createCriteria(dalEntity.getName());
    criteria.setFilterOnActive(false);
    criteria.add(Restrictions.eq(BaseOBObject.ID, recordId));
    criteria.setProjection(columns);
    criteria.setFlushMode(FlushMode.MANUAL);
    Object row = criteria.uniqueResult();
    if (row == null) {
      return Collections.emptyList();
    }
    // A single projected column comes back as the bare value, several as an array.
    Object[] stored = row instanceof Object[] ? (Object[]) row : new Object[] { row };
    List<String> names = new ArrayList<>();
    for (int i = 0; i < stored.length; i++) {
      if (!isEmptyValue(stored[i])) {
        names.add(properties.get(i).getName());
      }
    }
    return names;
  }

  /**
   * Finds mandatory fields that were submitted by the user and still have no value after
   * default injection and callout cascade.
   *
   * @param body                request payload after defaults injection
   * @param adTab               AD tab being saved
   * @param userSubmittedFields DAL property names present in the original request, or null to
   *                            check all mandatory fields
   * @return missing mandatory DAL property names
   */
  public static List<String> findMissingMandatoryFields(JSONObject body, Tab adTab,
      Set<String> userSubmittedFields) {
    List<String> missing = new ArrayList<>();
    if (body == null || adTab == null || adTab.getTable() == null) {
      return missing;
    }
    try {
      Entity dalEntity = ModelProvider.getInstance()
          .getEntityByTableId(adTab.getTable().getId());
      if (dalEntity == null) {
        return missing;
      }
      collectMissingFields(body, adTab, userSubmittedFields, missing, dalEntity);
    } catch (Exception e) {
      log.error("Error checking missing mandatory fields for tab {}", adTab.getName(), e);
      throw new OBException("Error checking missing mandatory fields", e);
    }
    return missing;
  }

  /**
   * Finds all mandatory fields that still have no value after default injection and callout
   * cascade.
   *
   * @param body  request payload after defaults injection
   * @param adTab AD tab being saved
   * @return missing mandatory DAL property names
   */
  public static List<String> findMissingMandatoryFields(JSONObject body, Tab adTab) {
    return findMissingMandatoryFields(body, adTab, null);
  }

  private static void collectMissingFields(JSONObject body, Tab adTab,
      Set<String> userSubmittedFields, List<String> missing, Entity dalEntity) {
    for (Column column : adTab.getTable().getADColumnList()) {
      Property property = isSafePrimitive(column) ? null
          : resolveMandatoryProperty(column, dalEntity);
      if (property == null) {
        continue;
      }
      String propertyName = property.getName();
      if (shouldCheckSubmittedField(userSubmittedFields, propertyName)
          && isMissingValue(body, propertyName)) {
        missing.add(propertyName);
      }
    }
  }

  private static Property resolveMandatoryProperty(Column column, Entity dalEntity) {
    if (!column.isActive() || !column.isMandatory()
        || Boolean.TRUE.equals(column.isKeyColumn()) || isAuditColumn(column)) {
      return null;
    }
    Property property = dalEntity.getPropertyByColumnName(column.getDBColumnName());
    if (property == null || property.isAuditInfo()) {
      return null;
    }
    return property;
  }

  /** Audit identity and timestamps are supplied by the authenticated DAL context, never by clients. */
  private static boolean isAuditColumn(Column column) {
    String columnName = column.getDBColumnName();
    return "CREATED".equalsIgnoreCase(columnName)
        || "UPDATED".equalsIgnoreCase(columnName)
        || "CREATEDBY".equalsIgnoreCase(columnName)
        || "UPDATEDBY".equalsIgnoreCase(columnName);
  }

  private static boolean isSafePrimitive(Column column) {
    String referenceId = column.getReference() != null ? column.getReference().getId() : null;
    return SAFE_PRIMITIVE_REFS.contains(referenceId);
  }

  private static boolean shouldCheckSubmittedField(Set<String> userSubmittedFields,
      String propertyName) {
    return userSubmittedFields == null || userSubmittedFields.contains(propertyName);
  }

  private static boolean isMissingValue(JSONObject body, String propertyName) {
    return isEmptyValue(body.opt(propertyName));
  }

  private static boolean isEmptyValue(Object value) {
    return value == null || JSONObject.NULL.equals(value)
        || (value instanceof String && ((String) value).trim().isEmpty());
  }
}
