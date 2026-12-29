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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.FlushMode;
import org.hibernate.query.Query;
import org.openbravo.base.exception.OBException;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.schemaforge.NeoResponse;

/**
 * Adds {@code valueCount} to every definition row of an {@code attributeDefinition} read (ETP-6588): how many value
 * rows the definition has, of its own client. Settings uses it to offer Deactivate instead of Delete and to lock the
 * type of a field in use; the backend refuses deleting a definition with values whatever the client shows.
 */
public final class AttributeDefinitionValueCount {

  /** The key added to each definition row. */
  public static final String KEY = "valueCount";

  private AttributeDefinitionValueCount() {
  }

  /**
   * Adds {@value #KEY} to each row of {@code response.data}.
   *
   * @param result the definition read, list or by id; {@code null} or a body without rows is returned unchanged
   * @return the same response
   */
  public static NeoResponse attach(NeoResponse result) {
    JSONObject body = result == null ? null : result.getBody();
    JSONObject response = body == null ? null : body.optJSONObject("response");
    JSONArray rows = response == null ? null : response.optJSONArray("data");
    if (rows == null || rows.length() == 0) {
      return result;
    }
    try {
      List<String> ids = new ArrayList<>();
      for (int i = 0; i < rows.length(); i++) {
        JSONObject row = rows.optJSONObject(i);
        if (row != null && StringUtils.isNotBlank(row.optString("id", null))) {
          ids.add(row.getString("id"));
        }
      }
      Map<String, Long> counts = counts(ids);
      for (int i = 0; i < rows.length(); i++) {
        JSONObject row = rows.optJSONObject(i);
        if (row != null && row.has("id")) {
          row.put(KEY, counts.getOrDefault(row.optString("id"), 0L));
        }
      }
      return result;
    } catch (JSONException e) {
      throw new OBException("Could not add the value count of the custom fields", e);
    }
  }

  /**
   * The number of value rows per definition, counting only rows of the definition's own client.
   *
   * @param definitionIds the definitions of the page
   * @return the count by definition id; a definition without values is absent
   */
  static Map<String, Long> counts(List<String> definitionIds) {
    Map<String, Long> result = new HashMap<>();
    if (definitionIds.isEmpty()) {
      return result;
    }
    Query<Object[]> query = OBDal.getInstance().getSession().createQuery(
        "select v.attributeDefinition.id, count(v.id) from ETGO_Attr_Record_Value v"
            + " where v.attributeDefinition.id in (:definitions)"
            + " and v.client.id = v.attributeDefinition.client.id group by v.attributeDefinition.id",
        Object[].class);
    query.setParameterList("definitions", definitionIds);
    query.setHibernateFlushMode(FlushMode.MANUAL);
    for (Object[] row : query.list()) {
      result.put((String) row[0], ((Number) row[1]).longValue());
    }
    return result;
  }
}
