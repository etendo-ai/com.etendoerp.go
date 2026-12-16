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
 * All portions are Copyright © 2021–2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.mcp;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.Property;
import org.openbravo.dal.core.DalUtil;

import com.etendoerp.go.schemaforge.NeoPropertyPaths;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.selector.policy.AddressVirtualSelectorPolicy;

/**
 * ETP-6104: settles an {@code etendo_list} {@code orderBy} against the entity before core sees it.
 *
 * <p>Core puts a sort field it cannot resolve into the query text as is. Depending on the entity
 * that answered a 500 ({@code SQLGrammarException}, "re-sending it unchanged will fail the same
 * way") or, worse, a 200 with the rows left unsorted. Either way the caller could not tell what
 * went wrong, and in the second case it went on with an order it never got. Here every field is
 * resolved the way core will read it, and one that resolves to nothing is refused with 422 —
 * the same refusal a read-provider list already gives ({@link McpProvidedListQuery}).</p>
 *
 * <p>What sorts, as core already accepted it: a property name, {@code id}, a dotted path
 * ({@code businessPartner.name}), an identifier ({@code fk$_identifier}), a spec property-path
 * field, each optionally {@code -}prefixed or followed by {@code asc}/{@code desc}. A DB column
 * name (what the tool description used to ask for) is rewritten to its property, so it sorts
 * instead of being ignored. A field the spec excludes is refused with the same answer as one that
 * does not exist, as filters do ({@link McpQuerySupport}).</p>
 */
final class McpSortResolver {

  private static final String DESC_SUFFIX = " desc";
  private static final String ASC_SUFFIX = " asc";

  private McpSortResolver() {
  }

  /**
   * The list's {@code _sortBy}: {@link #resolve} plus the {@code id} tie-break. An entity with no
   * DAL model (never the case for a tab-backed list) keeps the order as given.
   *
   * @throws McpRoutingException 422 on {@code orderBy} for a field that does not resolve
   */
  static String sortByParameter(String orderBy, Entity dalEntity, SFEntity sfEntity,
      NeoPropertyPaths paths, String entityName) {
    String sortBy = dalEntity == null ? orderBy
        : resolve(orderBy, dalEntity, sfEntity, paths, entityName);
    return McpQuerySupport.withIdTieBreak(sortBy);
  }

  /**
   * The {@code orderBy} core should read: every field resolved, directions as {@code -} prefix.
   *
   * @param orderBy    the caller's {@code orderBy}, already checked as plain field names
   * @param dalEntity  the DAL entity the list reads
   * @param sfEntity   the SchemaForge entity, for the excluded fields and the refusal's list
   * @param paths      the entity's property-path fields
   * @param entityName the entity as the caller named it, for the refusal
   * @return the resolved order, comma-separated
   * @throws McpRoutingException 422 on {@code orderBy} for a field that does not resolve
   */
  static String resolve(String orderBy, Entity dalEntity, SFEntity sfEntity,
      NeoPropertyPaths paths, String entityName) {
    Set<String> excluded = new HashSet<>(McpQuerySupport.excludedPropertyNames(sfEntity, dalEntity));
    // As for filters (ETP-5852 M-118): the link to the parent stays usable even when unpublished.
    excluded.remove(McpParentScope.forEntity(sfEntity).getParentField());
    List<String> resolved = new ArrayList<>();
    for (String part : orderBy.split(",")) {
      String name = part.trim();
      if (name.isEmpty()) {
        continue;
      }
      boolean descending = name.startsWith("-");
      name = StringUtils.removeStart(name, "-").trim();
      String lower = name.toLowerCase(Locale.ROOT);
      if (lower.endsWith(DESC_SUFFIX)) {
        descending = true;
        name = name.substring(0, name.length() - DESC_SUFFIX.length()).trim();
      } else if (lower.endsWith(ASC_SUFFIX)) {
        name = name.substring(0, name.length() - ASC_SUFFIX.length()).trim();
      }
      String field = resolveField(name, dalEntity, excluded, paths);
      if (field == null) {
        throw McpRequestRefusals.sortFieldNotAvailable(name, entityName,
            McpQuerySupport.availableFilterNames(sfEntity, dalEntity));
      }
      resolved.add(descending ? "-" + field : field);
    }
    return String.join(",", resolved);
  }

  /** The field as core reads it, or {@code null} when it does not resolve or is excluded. */
  private static String resolveField(String name, Entity dalEntity, Set<String> excluded,
      NeoPropertyPaths paths) {
    if (paths != null && paths.isPathKey(name)) {
      return name; // rewritten to its path by NeoPropertyPaths#applyToReadParams
    }
    if (DalUtil.getPropertyFromPath(dalEntity, name) != null) {
      String root = StringUtils.split(name.replace(DalUtil.FIELDSEPARATOR, DalUtil.DOT),
          DalUtil.DOT)[0];
      return excluded.contains(root) ? null : name;
    }
    Property byColumn = dalEntity.getPropertyByColumnName(name, false);
    if (byColumn == null) {
      String rawColumn = AddressVirtualSelectorPolicy.rawColumnNameForPublishedName(name);
      byColumn = rawColumn == null ? null : dalEntity.getPropertyByColumnName(rawColumn, false);
    }
    return byColumn == null || excluded.contains(byColumn.getName()) ? null : byColumn.getName();
  }
}
