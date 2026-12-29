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
package com.etendoerp.go.mcp;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.criterion.Restrictions;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Column;
import org.openbravo.model.ad.ui.Tab;

import com.etendoerp.go.schemaforge.NeoFieldFilter;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFField;

/**
 * Read side of the {@code validation} section (ETP-4558) for code outside this package: the
 * declared constraints of an entity, keyed by the field's API key.
 *
 * <p>Only the field's <b>own</b> {@code MCP_CONFIG} is read: a {@code validation} section at entity
 * or spec level is never inherited by fields, and a problem in an unrelated section of another level
 * cannot make the field's constraints disappear. Fields the caller cannot send are left out: not
 * included, or read-only. A field whose own payload is unusable is skipped and logged at error level,
 * never half-applied.</p>
 *
 * <p>Two constraints are dropped by structure, so the contract's form hints never refuse a value the
 * write path accepts: {@code required} on a field with a configured default (the server fills it),
 * and {@code minLength}/{@code maxLength} on a column that is not text. The contract derives
 * {@code maxLength} from {@code AD_COLUMN.FIELDLENGTH}, which on a number, date, boolean or reference
 * column is a storage size, not a count of characters the client types.</p>
 *
 * <p>The result is cached per entity in {@link McpConfigCache} and dropped by
 * {@link McpConfigInvalidationObserver} when the entity or one of its fields is saved, the same
 * invalidation every other {@code MCP_CONFIG} reader relies on.</p>
 */
public final class McpFieldValidationRules {

  private static final Logger log = LogManager.getLogger(McpFieldValidationRules.class);
  private static final String CACHE_PREFIX = "validationRules:";

  private McpFieldValidationRules() {
  }

  /**
   * Reads the declared {@code validation} constraints of every sendable field of an entity.
   *
   * @param sfEntity the SchemaForge entity; {@code null} yields no rules
   * @return API key to constraints, empty when nothing is declared; unmodifiable and shared, so
   *     neither the map nor its constraint objects may be changed
   */
  public static Map<String, JSONObject> forEntity(SFEntity sfEntity) {
    if (sfEntity == null) {
      return Collections.emptyMap();
    }
    return McpConfigCache.parsedConfig(cacheKey(sfEntity.getId()), () -> load(sfEntity));
  }

  /**
   * The {@link McpConfigCache} key of an entity's rules: its record id, prefixed so it never meets
   * the entity's own parsed {@code MCP_CONFIG} entry.
   */
  static String cacheKey(String entityId) {
    return entityId == null ? null : CACHE_PREFIX + entityId;
  }

  private static Map<String, JSONObject> load(SFEntity sfEntity) {
    Map<String, JSONObject> rules = new LinkedHashMap<>();
    // ETGO_SF_FIELD is system-level metadata: read it in admin mode, or a tenant caller's client/org
    // filter hides every row and the check would pass silently.
    OBContext.setAdminMode(false);
    try {
      collect(sfEntity, rules);
    } finally {
      OBContext.restorePreviousMode();
    }
    return Collections.unmodifiableMap(rules);
  }

  private static void collect(SFEntity sfEntity, Map<String, JSONObject> rules) {
    OBCriteria<SFField> crit = OBDal.getInstance().createCriteria(SFField.class);
    crit.add(Restrictions.eq(SFField.PROPERTY_ETGOSFENTITY + ".id", sfEntity.getId()));
    crit.add(Restrictions.eq(SFField.PROPERTY_ISACTIVE, true));
    List<SFField> fields = crit.list();
    Entity dalEntity = dalEntityOf(sfEntity);
    for (SFField field : fields) {
      if (!Boolean.TRUE.equals(field.isIncluded()) || Boolean.TRUE.equals(field.isReadOnly())) {
        continue;
      }
      Property property = propertyOf(dalEntity, field);
      String apiKey = apiKeyOf(field, property);
      JSONObject body = ownValidation(field, apiKey);
      if (body != null && apiKey == null) {
        log.error("Declarative validation NOT enforced: a field has constraints but no API key");
      } else if (body != null) {
        rules.put(apiKey, applicable(field, property, body));
      }
    }
  }

  private static Entity dalEntityOf(SFEntity sfEntity) {
    Tab tab = sfEntity.getADTab();
    return tab == null || tab.getTable() == null ? null
        : ModelProvider.getInstance().getEntity(tab.getTable().getName(), false);
  }

  private static Property propertyOf(Entity dalEntity, SFField field) {
    Column column = field.getADColumn();
    return dalEntity == null || column == null ? null
        : dalEntity.getPropertyByColumnName(column.getDBColumnName(), false);
  }

  /**
   * The key the client sends the field under: its {@code JAVA_QUALIFIER}, or — when the contract
   * name equals the AD column name and the push left it empty — the column's DAL property name,
   * which is the key {@code NeoFieldFilter} uses for such a field. {@code null} when neither exists.
   */
  private static String apiKeyOf(SFField field, Property property) {
    String qualifier = StringUtils.trimToNull(NeoFieldFilter.apiKeyOf(field));
    if (qualifier != null) {
      return qualifier;
    }
    return property == null ? null : property.getName();
  }

  /** The body without the constraints that cannot apply to this field (see the class comment). */
  private static JSONObject applicable(SFField field, Property property, JSONObject body) {
    boolean dropRequired = hasDefault(field) && body.has(McpValidationSection.REQUIRED);
    boolean dropLength = property != null && !isText(property)
        && (body.has(McpValidationSection.MIN_LENGTH) || body.has(McpValidationSection.MAX_LENGTH));
    if (!dropRequired && !dropLength) {
      return body;
    }
    JSONObject copy = copyOf(body);
    if (dropRequired) {
      copy.remove(McpValidationSection.REQUIRED);
    }
    if (dropLength) {
      copy.remove(McpValidationSection.MIN_LENGTH);
      copy.remove(McpValidationSection.MAX_LENGTH);
    }
    return copy;
  }

  /** A text column: a primitive DAL property held as a {@link String}, not a reference. */
  private static boolean isText(Property property) {
    return property.isPrimitive() && String.class.equals(property.getPrimitiveObjectType());
  }

  /** The field's own {@code validation} body, or {@code null} when absent or unusable. */
  private static JSONObject ownValidation(SFField field, String apiKey) {
    String label = apiKey == null ? "(no API key)" : apiKey;
    Object raw = field.get(McpEntityConfig.PROPERTY_MCP_CONFIG);
    if (raw == null || StringUtils.isBlank(String.valueOf(raw))) {
      return null;
    }
    try {
      JSONObject body = new JSONObject(String.valueOf(raw)).optJSONObject(McpValidationSection.NAME);
      if (body == null) {
        return null;
      }
      List<String> problems = McpValidationSection.validate(body);
      if (!problems.isEmpty()) {
        log.error("Declarative validation NOT enforced for field {}: {}", label,
            String.join("; ", problems));
        return null;
      }
      return body;
    } catch (JSONException e) {
      log.error("Declarative validation NOT enforced for field {}: MCP_CONFIG is not valid JSON",
          label);
      return null;
    }
  }

  private static boolean hasDefault(SFField field) {
    return StringUtils.isNotBlank(field.getDefaultValue())
        || (field.getADColumn() != null
            && StringUtils.isNotBlank(field.getADColumn().getDefaultValue()));
  }

  /** A copy of a just-parsed body, so a dropped constraint never touches the parsed one. */
  private static JSONObject copyOf(JSONObject body) {
    try {
      return new JSONObject(body.toString());
    } catch (JSONException e) {
      // Cannot happen for a body that was just parsed; never keep a constraint that must not apply.
      throw new IllegalStateException("Could not copy a validation body", e);
    }
  }
}
