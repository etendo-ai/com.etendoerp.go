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

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.hibernate.query.Query;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.schemaforge.MessageKeyedException;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue;

/**
 * The {@code mandatory} flag of a custom field (ETP-6693). It binds only while the definition is active: an
 * inactive mandatory field is neither required nor protected. The rule is never applied retroactively: marking a
 * field mandatory does not touch the records that already lack it, they are refused only when their custom fields
 * are next written as a whole or their record is completed.
 *
 * <ul>
 *   <li>A mandatory value cannot be cleared: {@code null} in a record write, the delete of the value row, or its
 *       deactivation ({@value ConfigurableAttributeRules#MSG_MANDATORY}).</li>
 *   <li>A record write must leave every active mandatory field of the window with a value
 *       ({@link AttributeRecordValues}).</li>
 *   <li>A record of a window with a lock rule cannot be completed while one is empty
 *       ({@link CustomFieldsCompletionGuard}).</li>
 * </ul>
 */
public final class CustomFieldMandatory {

  private static final String CLIENT = "client";

  private CustomFieldMandatory() {
  }

  /**
   * Whether the {@code mandatory} flag of a definition binds.
   *
   * @param definition a definition, or {@code null}
   * @return {@code true} for an active definition marked mandatory
   */
  public static boolean binds(ETGOAttrDef definition) {
    return definition != null && Boolean.TRUE.equals(definition.isActive())
        && Boolean.TRUE.equals(definition.isMandatory());
  }

  /**
   * The refusal of clearing the value of a mandatory field.
   *
   * @param definition the mandatory definition
   * @return the keyed exception, worded with the field's name
   */
  public static MessageKeyedException clearingRefused(ETGOAttrDef definition) {
    return MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_MANDATORY, definition.getName());
  }

  /**
   * The mandatory definitions among {@code definitions} that have no active value for the record, in the order
   * given.
   *
   * @param definitions candidate definitions; those whose flag does not bind are skipped
   * @param recordId    the record
   * @param clientId    the client of the record's values
   * @param filled      ids of definitions the caller is about to give a value; they count as filled
   * @return the definitions still without a value, never {@code null}
   */
  static List<ETGOAttrDef> missing(Collection<ETGOAttrDef> definitions, String recordId, String clientId,
      Set<String> filled) {
    List<ETGOAttrDef> required = definitions.stream()
        .filter(CustomFieldMandatory::binds)
        .filter(definition -> !filled.contains(definition.getId()))
        .collect(Collectors.toList());
    if (required.isEmpty()) {
      return List.of();
    }
    Set<String> withValue = definitionsWithActiveValue(recordId, clientId,
        required.stream().map(ETGOAttrDef::getId).collect(Collectors.toList()));
    List<ETGOAttrDef> result = new ArrayList<>();
    for (ETGOAttrDef definition : required) {
      if (!withValue.contains(definition.getId())) {
        result.add(definition);
      }
    }
    return result;
  }

  /** The ids, among {@code definitionIds}, of the definitions the record holds an active value of. */
  private static Set<String> definitionsWithActiveValue(String recordId, String clientId, List<String> definitionIds) {
    Query<ETGOAttrRecordValue> query = OBDal.getInstance().getSession().createQuery(
        "select v from ETGO_Attr_Record_Value v where v.recordId = :record"
            + " and v.attributeDefinition.id in (:definitions) and v.client.id = :client and v.active = true",
        ETGOAttrRecordValue.class);
    query.setParameter("record", recordId);
    query.setParameterList("definitions", definitionIds);
    query.setParameter(CLIENT, clientId);
    Set<String> result = new HashSet<>();
    for (ETGOAttrRecordValue value : query.list()) {
      if (Boolean.TRUE.equals(value.isActive()) && value.getAttributeDefinition() != null) {
        result.add(value.getAttributeDefinition().getId());
      }
    }
    return result;
  }
}
