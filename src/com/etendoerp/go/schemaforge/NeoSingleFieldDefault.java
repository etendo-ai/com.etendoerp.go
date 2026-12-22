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

package com.etendoerp.go.schemaforge;

import java.util.function.Predicate;

import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.base.model.Entity;
import org.openbravo.base.secureApp.VariablesSecureApp;
import org.openbravo.dal.core.OBContext;
import org.openbravo.model.ad.datamodel.Column;
import org.openbravo.service.db.DalConnectionProvider;

import com.etendoerp.go.schemaforge.data.SFField;

/**
 * The value the {@code /defaults} endpoint would show for ONE field of an entity, resolved by the
 * same chain as the endpoint itself ({@link NeoDefaultsService}: column default, preferences, then
 * the first combo option) without building the rest of the form.
 *
 * <p>Generic: it names no entity. Callers that need a field's form default outside the endpoint
 * (the invoice inbox, which must show what the purchase invoice header would) use this instead of
 * repeating the chain or its ordering query.</p>
 */
final class NeoSingleFieldDefault {

  private NeoSingleFieldDefault() {
  }

  /**
   * Resolves the default of one field.
   *
   * @param ctx      a context carrying the entity, its tab and (in the request body) the
   *                 organization of the record, which the combo fallback uses to scope its options
   * @param sfField  the included field of {@code ctx.getSfEntity()}
   * @param parentId the parent record id, or {@code null}
   * @return the resolved value (an id for a foreign key), or {@code null} when the endpoint would
   *         leave the field empty
   * @throws JSONException never in practice; declared by the shared fallback
   */
  static Object resolve(NeoContext ctx, SFField sfField, String parentId) throws JSONException {
    OBContext.setAdminMode();
    try {
      Column column = sfField.getADColumn();
      Entity dalEntity = NeoDefaultsCascadeHelper.resolveDalEntity(ctx.getSfEntity());
      String propertyName = NeoDefaultsCascadeHelper.resolvePropertyName(dalEntity,
          column.getDBColumnName());
      VariablesSecureApp vars = NeoDefaultsService.buildVariablesSecureApp(ctx.getObContext(),
          ctx.getAdTab());
      DalConnectionProvider conn = new DalConnectionProvider(false);
      String windowId = NeoDefaultsService.resolveWindowId(ctx.getSfEntity());
      NeoDefaultsService.FieldDefaultRequest request = new NeoDefaultsService.FieldDefaultRequest(
          column, parentId, vars, conn, windowId, ctx).withSfFieldDefault(sfField.getDefaultValue());
      JSONObject resolved = new JSONObject();
      NeoDefaultsService.applyDefaultWithComboFallback(request, sfField,
          NeoDefaultsService.resolveFieldDefault(request), resolved, propertyName, dalEntity);
      return resolved.opt(propertyName);
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * Resolves the default of one field, but only to a value the caller accepts: the endpoint's own
   * value when it passes {@code accept}, otherwise the first combo option that does (options are
   * filtered BEFORE the first is taken). Generic: the caller owns the acceptance rule.
   *
   * @param ctx      see {@link #resolve}
   * @param sfField  see {@link #resolve}
   * @param parentId see {@link #resolve}
   * @param accept   whether a value (an id for a foreign key) is usable
   * @param scan     how many combo options to read when the endpoint's value is not accepted
   * @return the accepted value, or {@code null} when there is none
   * @throws JSONException never in practice; declared by the shared fallback
   */
  static Object resolveAccepted(NeoContext ctx, SFField sfField, String parentId,
      Predicate<String> accept, int scan) throws JSONException {
    Object value = resolve(ctx, sfField, parentId);
    if (value != null && accept.test(value.toString())) {
      return value;
    }
    OBContext.setAdminMode();
    try {
      for (String id : NeoDefaultsService.comboOptionIds(sfField.getADColumn(), ctx, parentId,
          scan)) {
        if (accept.test(id)) {
          return id;
        }
      }
      return null;
    } finally {
      OBContext.restorePreviousMode();
    }
  }
}
