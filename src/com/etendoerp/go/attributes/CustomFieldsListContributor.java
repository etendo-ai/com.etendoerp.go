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

import javax.enterprise.context.Dependent;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoListContributor;
import com.etendoerp.go.schemaforge.NeoListNarrowing;
import com.etendoerp.go.schemaforge.NeoListPage;
import com.etendoerp.go.schemaforge.NeoRefusalException;
import com.etendoerp.go.schemaforge.NeoResponse;

/**
 * Plugs custom fields into every NEO REST list through the generic {@link NeoListContributor} hook: the
 * attribute filter/sort page ({@link AttributeListQuery}) and the {@code attrGrid=true} payload
 * ({@link AttributeGridPayload}), and the same attribute filter on every other read over the list's filtered set (a
 * {@code _distinct} value fetch, a {@code _summary} fetch, the list's whole-set aggregates). All decline at once for
 * a list without attribute parameters. On a list, the {@code custom-fields} flag and the parameter checks already
 * ran at the toggle point ({@link CustomFieldsFlag#refusalForListParameters}) before any of this; a
 * {@code _distinct} fetch skips the hook pipeline, so {@link #listNarrowing} runs that toggle point itself.
 */
@Dependent
public class CustomFieldsListContributor implements NeoListContributor {

  @Override
  public NeoListPage listPage(NeoContext context, String readPredicate) {
    // The read predicate is already in the DAL params the attribute page starts from (core's where clause).
    return AttributeListQuery.page(context);
  }

  @Override
  public NeoResponse enrichList(NeoContext context, NeoResponse response) {
    NeoResponse grid = AttributeGridPayload.requested(context) ? AttributeGridPayload.attach(context, response)
        : response;
    // ETP-6584: the public API's payload; it declines by itself (flag off, another entity, an error response).
    return CustomFieldValuesPayload.attach(context, grid);
  }

  /**
   * ETP-6832 / ETP-6833: a {@code _distinct} value fetch, a {@code _summary} fetch and the list's whole-set
   * aggregates are narrowed by the attribute filter exactly as the list page is. A {@code _distinct} fetch is served
   * before the hook pipeline, so the toggle point runs here (again, harmlessly, for the others): flag off, a window
   * that does not accept custom fields, a read by id or an orphan parameter answer the same refusal as on the list.
   */
  @Override
  public NeoListNarrowing listNarrowing(NeoContext context) {
    requireAccepted(CustomFieldsFlag.refusalForListParameters(context));
    return AttributeListQuery.narrowing(context);
  }

  /** ETP-6828: an attribute condition inside {@code criteria}, so it can be ORed with native ones. */
  @Override
  public String criteriaKey() {
    return AttributeListRequest.CRITERIA_FILTER;
  }

  @Override
  public NeoListNarrowing criteriaPredicate(NeoContext context, JSONObject condition, int index) {
    if (index == 0) {
      // The toggle point answers for the whole request: once is enough.
      requireAccepted(CustomFieldsFlag.refusalForCriteriaCondition(context));
    }
    return AttributeListQuery.criteriaPredicate(context, condition, index);
  }

  private static void requireAccepted(NeoResponse refusal) {
    if (refusal != null) {
      throw new NeoRefusalException(refusal, messageKeyOf(refusal));
    }
  }

  /** The first {@code messageKeys} entry of a refusal body, or its {@code code}. */
  private static String messageKeyOf(NeoResponse refusal) {
    JSONObject error = refusal.getBody() == null ? null : refusal.getBody().optJSONObject("error");
    if (error == null) {
      return null;
    }
    JSONArray keys = error.optJSONArray("messageKeys");
    return keys != null && keys.length() > 0 ? keys.optString(0) : error.optString("code", null);
  }

  /** ETP-6584: a read by id carries the custom fields of its record when asked with {@code attrValues=true}. */
  @Override
  public NeoResponse enrichRead(NeoContext context, NeoResponse response) {
    return CustomFieldValuesPayload.attach(context, response);
  }
}
