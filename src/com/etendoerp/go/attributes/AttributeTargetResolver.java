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
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Table;

/** Resolves configurable-attribute targets from trusted AD metadata and enforces tenant visibility. */
public final class AttributeTargetResolver {
  private AttributeTargetResolver() { }

  /** Resolve a business table only when its DAL entity has the standard tenant ownership properties. */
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

  /** Resolve a record and require both readable tenant ownership and an active row when applicable. */
  public static BaseOBObject record(Table table, String recordId, String clientId, List<String> readableOrgs) {
    if (StringUtils.isBlank(recordId) || recordId.length() > 32 || clientId == null || readableOrgs == null
        || readableOrgs.isEmpty()) {
      return null;
    }
    Entity entity = entity(table);
    String hql = "select r from " + entity.getName() + " r where r.id = :id and r.client.id = :client"
        + " and r.organization.id in (:orgs)";
    if (entity.getProperty("active") != null) {
      hql += " and r.active = true";
    }
    Query<BaseOBObject> query = OBDal.getInstance().getSession().createQuery(hql, BaseOBObject.class);
    query.setParameter("id", recordId);
    query.setParameter("client", clientId);
    query.setParameterList("orgs", readableOrgs);
    query.setMaxResults(1);
    return query.uniqueResult();
  }

  /** Batch-validates page ids against the metadata-resolved entity and the caller's readable tenant scope. */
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

  public static List<String> readableOrganizations() {
    return Arrays.asList(OBContext.getOBContext().getReadableOrganizations());
  }
}
