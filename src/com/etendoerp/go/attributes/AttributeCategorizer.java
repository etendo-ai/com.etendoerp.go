/*
 * *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"); you may not use this file except in compliance with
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
import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.hibernate.criterion.Restrictions;
import org.hibernate.query.Query;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Column;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.domain.ReferencedTable;

import com.etendoerp.go.schemaforge.data.ETGOAttrTableConfig;
import com.etendoerp.go.schemaforge.selector.meta.SelectorDescriptorResolver;

/** Resolves the optional, dictionary-configured categorizer for a target table. */
public final class AttributeCategorizer {

  public static final String TABLEDIR_REFERENCE = "19";
  public static final String SEARCH_REFERENCE = "30";

  /** Resolved and validated metadata; HQL property names come only from AD metadata. */
  public static final class Config {
    private final Table table;
    private final Column column;
    private final Table targetTable;
    private final Entity targetEntity;
    private final String sourceProperty;
    private final String displayProperty;

    private Config(Table table, Column column, Table targetTable, Entity targetEntity, String sourceProperty,
        String displayProperty) {
      this.table = table;
      this.column = column;
      this.targetTable = targetTable;
      this.targetEntity = targetEntity;
      this.sourceProperty = sourceProperty;
      this.displayProperty = displayProperty;
    }

    public Table getTable() { return table; }
    public Column getColumn() { return column; }
    public Table getTargetTable() { return targetTable; }
    public Entity getTargetEntity() { return targetEntity; }
    public String getSourceProperty() { return sourceProperty; }
    public String getDisplayProperty() { return displayProperty; }
  }

  private AttributeCategorizer() {
  }

  /** @return configured categorizer, or {@code null} when the table has no configuration. */
  public static Config forTable(Table table) {
    if (table == null) {
      return null;
    }
    OBCriteria<ETGOAttrTableConfig> criteria = OBDal.getInstance().createCriteria(ETGOAttrTableConfig.class);
    criteria.add(Restrictions.eq("table", table));
    criteria.add(Restrictions.eq("active", true));
    criteria.setMaxResults(2);
    List<ETGOAttrTableConfig> rows = criteria.list();
    if (rows.isEmpty()) {
      return null;
    }
    if (rows.size() != 1) {
      throw new OBException("The target table has more than one configured attribute categorizer");
    }
    return resolve(table, rows.get(0).getCategorizerColumn());
  }

  /** Validates that the selected AD column is a supported reference on the configured table. */
  public static Config resolve(Table table, Column column) {
    if (table == null || column == null || column.getTable() == null
        || !table.getId().equals(column.getTable().getId())) {
      throw new OBException("The categorizer column must belong to the configured target table");
    }
    String referenceId = column.getReference() == null ? null : column.getReference().getId();
    if (!TABLEDIR_REFERENCE.equals(referenceId) && !SEARCH_REFERENCE.equals(referenceId)) {
      throw new OBException("The categorizer must use a TableDir or a single-table Search reference");
    }

    Entity sourceEntity = ModelProvider.getInstance().getEntityByTableName(table.getDBTableName());
    if (sourceEntity == null) {
      throw new OBException("No DAL entity is available for the configured target table");
    }
    Property sourceProperty = sourceProperty(sourceEntity, column.getDBColumnName());
    if (sourceProperty == null || sourceProperty.isPrimitive() || sourceProperty.getTargetEntity() == null) {
      throw new OBException("The categorizer column must map to a reference property in the DAL model");
    }

    Table referencedTable = resolveReferencedTable(column, referenceId);
    if (referencedTable == null || !referencedTable.getDBTableName()
        .equalsIgnoreCase(sourceProperty.getTargetEntity().getTableName())) {
      throw new OBException("The categorizer reference does not resolve to one DAL table");
    }
    if (sourceProperty.getTargetEntity().getProperty("client") == null
        || sourceProperty.getTargetEntity().getProperty("organization") == null) {
      throw new OBException("The categorizer target must support client and organization visibility");
    }
    String displayProperty = SelectorDescriptorResolver.findIdentifierProperty(sourceProperty.getTargetEntity());
    if (StringUtils.isBlank(displayProperty)
        || sourceProperty.getTargetEntity().getProperty(displayProperty) == null) {
      throw new OBException("The categorizer reference table has no safe identifier property");
    }
    return new Config(table, column, referencedTable, sourceProperty.getTargetEntity(), sourceProperty.getName(),
        displayProperty);
  }

  /** Resolves an option id only when it belongs to the definition owner client and readable orgs. */
  public static BaseOBObject value(Config config, String valueId, String ownerClientId) {
    if (config == null || StringUtils.isBlank(valueId) || valueId.length() > 32
        || !valueId.matches("[A-Za-z0-9_-]{1,32}")) {
      return null;
    }
    List<String> orgs = Arrays.asList(OBContext.getOBContext().getReadableOrganizations());
    if (orgs.isEmpty()) {
      return null;
    }
    String hql = "select v from " + config.targetEntity.getName() + " v where v.id = :id"
        + " and v.client.id = :client and v.organization.id in (:orgs)";
    if (config.targetEntity.getProperty("active") != null) {
      hql += " and v.active = true";
    }
    Query<BaseOBObject> query = OBDal.getInstance().getSession().createQuery(hql, BaseOBObject.class);
    query.setParameter("id", valueId);
    query.setParameter("client", ownerClientId);
    query.setParameterList("orgs", orgs);
    query.setMaxResults(1);
    return query.uniqueResult();
  }

  private static Property sourceProperty(Entity entity, String columnName) {
    for (Property property : entity.getProperties()) {
      if (StringUtils.equalsIgnoreCase(property.getColumnName(), columnName)) {
        return property;
      }
    }
    return null;
  }

  private static Table resolveReferencedTable(Column column, String referenceId) {
    if (TABLEDIR_REFERENCE.equals(referenceId)) {
      String dbColumn = column.getDBColumnName();
      if (StringUtils.isBlank(dbColumn) || !dbColumn.toUpperCase().endsWith("_ID")) {
        return null;
      }
      String tableName = dbColumn.substring(0, dbColumn.length() - 3);
      OBCriteria<Table> criteria = OBDal.getInstance().createCriteria(Table.class);
      criteria.add(Restrictions.eq("dBTableName", tableName));
      criteria.setMaxResults(2);
      List<Table> tables = criteria.list();
      return tables.size() == 1 ? tables.get(0) : null;
    }

    if (column.getReferenceSearchKey() == null) {
      return null;
    }
    OBCriteria<ReferencedTable> criteria = OBDal.getInstance().createCriteria(ReferencedTable.class);
    criteria.add(Restrictions.eq("reference", column.getReferenceSearchKey()));
    criteria.setMaxResults(2);
    List<ReferencedTable> tables = criteria.list();
    return tables.size() == 1 ? tables.get(0).getTable() : null;
  }
}
