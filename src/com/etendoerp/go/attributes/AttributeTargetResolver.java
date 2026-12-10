/*
 * *************************************************************************
 * The contents of this file are subject to the Etendo License (the "License").
 * You may not use this file except in compliance with the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * *************************************************************************
 */

package com.etendoerp.go.attributes;

import java.util.Arrays;
import java.util.List;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.hibernate.query.Query;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Table;

/** Resolves configurable-attribute targets from trusted AD metadata and enforces tenant visibility. */
public final class AttributeTargetResolver {

  /** The column a document table keeps its lifecycle status in ({@link CustomFieldLock#DOCUMENT}). */
  static final String DOCUMENT_STATUS_COLUMN = "DocStatus";

  /**
   * The only document status in which a document's custom fields can be written: draft. Mirrors
   * {@code isEditableStatus} of the SPA ({@code tools/app-shell/src/lib/docStatus.js}), the single home of "editable
   * only in draft" there.
   */
  static final String EDITABLE_DOCUMENT_STATUS = "DR";

  /** The column a table marks a processed record with ({@link CustomFieldLock#DOCUMENT} and {@code PROCESSED}). */
  static final String PROCESSED_COLUMN = "Processed";

  private AttributeTargetResolver() { }

  /**
   * Whether the custom fields of a record can be written now, by the lock rule its window declares
   * ({@link CustomFieldTargets#lock}). The rule names columns, never an entity:
   * <ul>
   *   <li>{@link CustomFieldLock#DOCUMENT}: {@value #DOCUMENT_STATUS_COLUMN} must be {@value #EDITABLE_DOCUMENT_STATUS}
   *   and, when the table has it, {@value #PROCESSED_COLUMN} must not be Y;</li>
   *   <li>{@link CustomFieldLock#PROCESSED}: {@value #PROCESSED_COLUMN} must not be Y;</li>
   *   <li>{@link CustomFieldLock#NONE}: always editable.</li>
   * </ul>
   * A column the rule requires and the table lacks fails closed (not editable): the declaration is wrong, and a
   * write must not slip through it.
   *
   * @param record the target record
   * @param lock   the lock rule of the record's window
   * @return {@code true} when the record's custom fields can be written
   */
  public static boolean isEditable(BaseOBObject record, CustomFieldLock lock) {
    if (lock == CustomFieldLock.NONE) {
      return true;
    }
    Entity entity = record.getEntity();
    Property processed = columnProperty(entity, PROCESSED_COLUMN);
    if (lock == CustomFieldLock.DOCUMENT) {
      Property status = columnProperty(entity, DOCUMENT_STATUS_COLUMN);
      if (status == null || !EDITABLE_DOCUMENT_STATUS.equals(record.get(status.getName()))) {
        return false;
      }
      return processed == null || !isYes(record.get(processed.getName()));
    }
    return processed != null && !isYes(record.get(processed.getName()));
  }

  /** Whether a Yes/No value is yes, whether the DAL maps it as a boolean or as the {@code Y} text. */
  private static boolean isYes(Object value) {
    return Boolean.TRUE.equals(value) || "Y".equals(value);
  }

  /**
   * The property of an entity mapped to a column.
   *
   * @param entity     a DAL entity
   * @param columnName the database column name, compared ignoring case
   * @return the property, or {@code null} when the entity has no such column
   */
  static Property columnProperty(Entity entity, String columnName) {
    for (Property property : entity.getProperties()) {
      if (columnName.equalsIgnoreCase(property.getColumnName())) {
        return property;
      }
    }
    return null;
  }

  /**
   * Resolve a business table only when its DAL entity has the standard tenant ownership properties.
   *
   * @param table the AD table a definition targets
   * @return the DAL entity of the table, which has {@code id}, {@code client} and {@code organization} properties
   * @throws OBException when the table is missing, has no DB name, or maps to no such entity
   */
  public static Entity entity(Table table) {
    if (table == null || StringUtils.isBlank(table.getDBTableName())) {
      throw new OBException("An attribute definition needs a valid target table");
    }
    Entity entity = ModelProvider.getInstance().getEntityByTableId(table.getId());
    if (entity == null || entity.getProperty("id") == null || entity.getProperty("client") == null
        || entity.getProperty("organization") == null) {
      throw new OBException("The target table must map to a DAL entity with client and organization ownership");
    }
    return entity;
  }

  /**
   * Resolve a record and require readable tenant ownership, an active row when applicable and, when given, that the
   * record belongs to the window: {@code windowFilter} is the window's header-tab HQL where clause over alias
   * {@code e} (server metadata, never request text), see {@link CustomFieldTargets#windowFilter}.
   *
   * @param table        the AD table of the definition
   * @param recordId     the id of the record a value is written for
   * @param clientId     the client the record must belong to
   * @param readableOrgs the readable organization ids of the session; the record's organization must be one
   * @param windowFilter the window's header-tab where clause over alias {@code e}, or blank for none
   * @return the record, or {@code null} when the input is incomplete or no such record satisfies every condition
   */
  public static BaseOBObject findTargetRecord(Table table, String recordId, String clientId, List<String> readableOrgs,
      String windowFilter) {
    if (StringUtils.isBlank(recordId) || recordId.length() > 32 || clientId == null || readableOrgs == null
        || readableOrgs.isEmpty()) {
      return null;
    }
    Entity entity = entity(table);
    String hql = "select e from " + entity.getName() + " e where e.id = :id and e.client.id = :client"
        + " and e.organization.id in (:orgs)";
    if (entity.getProperty("active") != null) {
      hql += " and e.active = true";
    }
    if (StringUtils.isNotBlank(windowFilter)) {
      hql += " and (" + windowFilter + ")";
    }
    Query<BaseOBObject> query = OBDal.getInstance().getSession().createQuery(hql, BaseOBObject.class);
    query.setParameter("id", recordId);
    query.setParameter("client", clientId);
    query.setParameterList("orgs", readableOrgs);
    query.setMaxResults(1);
    return query.uniqueResult();
  }

  /**
   * Batch-validates page ids against the metadata-resolved entity and the caller's readable tenant scope.
   *
   * @param table        the AD table of the listed entity
   * @param ids          the record ids of the page
   * @param clients      the readable client ids of the session
   * @param readableOrgs the readable organization ids of the session
   * @return the subset of {@code ids} that are records of the table in those clients and organizations; empty when
   *     any argument is missing or empty
   */
  public static Set<String> readableRecordIds(Table table, Collection<String> ids, List<String> clients,
      List<String> readableOrgs) {
    if (ids == null || ids.isEmpty() || clients == null || clients.isEmpty() || readableOrgs == null
        || readableOrgs.isEmpty()) {
      return Set.of();
    }
    Entity entity = entity(table);
    String hql = "select e.id from " + entity.getName() + " e where e.id in (:ids)"
        + " and e.client.id in (:clients) and e.organization.id in (:orgs)";
    Query<String> query = OBDal.getInstance().getSession().createQuery(hql, String.class);
    query.setParameterList("ids", ids);
    query.setParameterList("clients", clients);
    query.setParameterList("orgs", readableOrgs);
    return new HashSet<>(query.list());
  }

  /**
   * The readable organizations of the current session.
   *
   * @return the organization ids of {@code OBContext#getReadableOrganizations()}
   */
  public static List<String> readableOrganizations() {
    return Arrays.asList(OBContext.getOBContext().getReadableOrganizations());
  }
}
