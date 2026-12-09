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

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import org.hibernate.FlushMode;
import org.hibernate.query.Query;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.base.model.Entity;
import org.openbravo.model.ad.datamodel.Table;

import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoListPage;
import com.etendoerp.go.schemaforge.NeoReadPredicates;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * Filter and sort a NEO entity list by an attribute value (ETP-5977, H9): the DAL side. Parsing is
 * {@link AttributeListRequest}, the HQL is {@link AttributeListHql}; this class resolves the definitions
 * the request names, runs the two queries and returns the page. A request with no attribute parameter is not touched.
 */
public final class AttributeListQuery {

  private static final int MAX_PAGE = 1000;

  private AttributeListQuery() {
  }

  /**
   * Reads one page of the window's header list filtered and/or sorted by attribute values: the ids of the page
   * and the total (exact when {@code _noCount=false}, otherwise inferred from the page).
   *
   * @param context       the REST list read context; its AD tab identifies the target table
   * @param readPredicate the entity's own read predicate over alias {@code e} (HQL, server built), or blank
   * @return the page, or {@code null} when the request names no attribute filter or sort
   * @throws IllegalArgumentException when an attribute parameter is invalid
   */
  public static NeoListPage page(NeoContext context, String readPredicate) {
    Map<String, String> q = context.getQueryParams();
    if (!AttributeListRequest.applies(q)) {
      return null;
    }
    if (!CustomFieldTargets.isHeaderRequest(context)) {
      throw new IllegalArgumentException("Custom fields are not available for this window");
    }
    Table targetTable = context.getAdTab() == null ? null : context.getAdTab().getTable();
    Entity targetEntity = AttributeTargetResolver.entity(targetTable);
    SFSpec targetSpec = context.getSfEntity().getETGOSFSpec();
    AttributeListRequest request = AttributeListRequest.parse(q, id -> definition(id, targetSpec));
    OBContext obContext = OBContext.getOBContext();
    // The page must hold only this window's rows: its header-tab filter joins the entity's own predicate.
    String windowPredicate = NeoReadPredicates.and(CustomFieldTargets.windowFilter(context.getAdTab()), readPredicate);
    AttributeListHql hql = AttributeListHql.build(request, targetEntity.getName(), windowPredicate,
        Arrays.asList(obContext.getReadableClients()), Arrays.asList(obContext.getReadableOrganizations()));

    int start = parseInt(q.get("_startRow"), 0);
    int size = Math.min(Math.max(parseInt(q.get("_endRow"), 99) - start + 1, 1), MAX_PAGE);

    Query<String> ids = OBDal.getInstance().getSession().createQuery(hql.getIdsHql(), String.class);
    bind(ids, hql.getIdsBinds());
    ids.setFirstResult(start);
    ids.setMaxResults(size);
    ids.setHibernateFlushMode(FlushMode.MANUAL);
    List<String> page = ids.list();

    long total;
    if ("false".equalsIgnoreCase(q.get("_noCount"))) {
      Query<Long> count = OBDal.getInstance().getSession().createQuery(hql.getCountHql(), Long.class);
      bind(count, hql.getCountBinds());
      count.setHibernateFlushMode(FlushMode.MANUAL);
      total = count.uniqueResult();
    } else {
      // Same inference core makes without an exact count: what was read, plus one when the page is full.
      total = (long) start + page.size() + (page.size() >= size ? 1 : 0);
    }
    return new NeoListPage(page, total);
  }

  /** The definition must be active, belong to the request's window (spec) and to a readable client. */
  private static AttributeListRequest.Definition definition(String id, SFSpec targetSpec) {
    ETGOAttrDef def = OBDal.getInstance().get(ETGOAttrDef.class, id);
    boolean usable = def != null && def.isActive()
        && def.getSpec() != null && targetSpec != null
        && def.getSpec().getId().equals(targetSpec.getId())
        && Arrays.asList(OBContext.getOBContext().getReadableClients()).contains(def.getClient().getId());
    if (!usable) {
      throw new IllegalArgumentException("The attribute definition is not an active definition of this client");
    }
    String dataType = def.getDataType();
    return new AttributeListRequest.Definition(def.getId(), "N".equals(dataType), "D".equals(dataType),
        "L".equals(dataType));
  }

  private static int parseInt(String value, int fallback) {
    try {
      return value == null ? fallback : Integer.parseInt(value.trim());
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  private static void bind(Query<?> query, Map<String, Object> binds) {
    for (Map.Entry<String, Object> e : binds.entrySet()) {
      if (e.getValue() instanceof Collection) {
        query.setParameterList(e.getKey(), (Collection<?>) e.getValue());
      } else {
        query.setParameter(e.getKey(), e.getValue());
      }
    }
  }
}
