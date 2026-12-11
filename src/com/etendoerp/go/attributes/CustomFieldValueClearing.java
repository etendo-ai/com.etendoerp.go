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

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.query.Query;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue;

/**
 * ETP-6693: the single-value endpoint's answer to clearing the value of a mandatory field, with the definition named
 * in {@code error.field}, as the record write names it. {@link AttributeValueEventHandler} enforces the same rule on
 * every write path (batch, any DAL write), as a keyed refusal without the field; this pre-check only adds the field
 * on the REST and MCP single-value calls.
 *
 * <p>It answers only what the event handler would refuse for this reason: a value of another client or of an
 * unreadable organization, an orphan, or one of a record its window's lock closes is left to the default handling,
 * so the neutral "Record not found" and the lock refusal keep answering first.</p>
 */
public final class CustomFieldValueClearing {

  private static final String ACTIVE = ETGOAttrRecordValue.PROPERTY_ACTIVE;

  private CustomFieldValueClearing() {
  }

  /**
   * Whether an update body deactivates the value.
   *
   * @param body the update body, or {@code null}
   * @return {@code true} when {@code active} is sent as {@code false}, {@code "false"} or {@code "N"}
   */
  public static boolean deactivates(JSONObject body) {
    if (body == null || !body.has(ACTIVE)) {
      return false;
    }
    Object active = body.opt(ACTIVE);
    if (active instanceof Boolean) {
      return !((Boolean) active);
    }
    String text = active == null || JSONObject.NULL.equals(active) ? null : String.valueOf(active).trim();
    return "false".equalsIgnoreCase(text) || "N".equalsIgnoreCase(text);
  }

  /**
   * The refusal of deleting or deactivating a value of an active mandatory field.
   *
   * @param valueId the id of the value row, or blank
   * @return 422 {@code business_rule} ({@value ConfigurableAttributeRules#MSG_MANDATORY}) with the definition id in
   *     {@code error.field}, or {@code null} when the rule does not apply or another answer comes first
   */
  public static NeoResponse refusal(String valueId) {
    if (StringUtils.isBlank(valueId)) {
      return null;
    }
    ETGOAttrRecordValue value = readableValue(valueId);
    if (value == null || !Boolean.TRUE.equals(value.isActive())) {
      return null;
    }
    ETGOAttrDef definition = value.getAttributeDefinition();
    if (!CustomFieldMandatory.binds(definition) || definition.getTable() == null) {
      return null;
    }
    BaseOBObject targetRecord = AttributeTargetResolver.findTargetRecord(definition.getTable(), value.getRecordId(),
        definition.getClient().getId(), AttributeTargetResolver.readableOrganizations(), null);
    if (targetRecord == null || !AttributeTargetResolver.isEditable(targetRecord,
        CustomFieldTargets.lock(definition.getSpec() == null ? null : definition.getSpec().getName()))) {
      return null;
    }
    return AttributeRecordValues.mandatoryRefusal(definition);
  }

  /** The value row when it belongs to a readable client and organization of the session, else {@code null}. */
  private static ETGOAttrRecordValue readableValue(String valueId) {
    OBContext obContext = OBContext.getOBContext();
    Query<ETGOAttrRecordValue> query = OBDal.getInstance().getSession().createQuery(
        "select v from ETGO_Attr_Record_Value v where v.id = :id and v.client.id in (:clients)"
            + " and v.organization.id in (:orgs)",
        ETGOAttrRecordValue.class);
    query.setParameter("id", valueId);
    query.setParameterList("clients", Arrays.asList(obContext.getReadableClients()));
    query.setParameterList("orgs", Arrays.asList(obContext.getReadableOrganizations()));
    query.setMaxResults(1);
    return query.uniqueResult();
  }
}
