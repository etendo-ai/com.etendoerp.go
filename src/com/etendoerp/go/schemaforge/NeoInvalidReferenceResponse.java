/*
 * *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance with
 * the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License  is  distributed  on  an  "AS IS"
 * basis, WITHOUT WARRANTY OF ANY KIND, either express or implied. See the
 * License for the specific language governing rights and limitations under
 * the License.
 * All portions are Copyright © 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import java.util.Arrays;

import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.base.structure.OrganizationEnabled;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

/**
 * Builds the stable REST response for a write refused by {@link NeoReferenceSelectorValidation}
 * (ETP-6176): a reference field was set to a record the app's selector does not offer in that
 * context. Same 422 flat shape as {@link NeoInactiveReferenceResponse}.
 */
final class NeoInvalidReferenceResponse {

  static final String ERROR_CODE = "REFERENCE_NOT_ALLOWED";
  /** The values the field's own selector offers, when the entity serves it (ETP-6284). */
  static final String KEY_OPTIONS = "options";

  /** The SPA's sentence naming the record; the unnamed one follows for when {@code name} is absent. */
  private static final String MESSAGE_KEY = "ETGO_ReferenceNotOffered";
  private static final String MESSAGE_KEY_UNNAMED = "ETGO_ReferenceNotOfferedUnnamed";

  private static final int STATUS_UNPROCESSABLE = 422;
  private static final Logger log = LogManager.getLogger(NeoInvalidReferenceResponse.class);

  private NeoInvalidReferenceResponse() {
  }

  static String detail(NeoReferenceSelectorValidation.RefusedReference refused) {
    return refused.detail();
  }

  static String hint(NeoReferenceSelectorValidation.RefusedReference refused) {
    String hint = "Choose a value the selector of '" + refused.fieldName() + "' returns for this"
        + " record — query the selector again with the record's current context.";
    return refused.options() != null && refused.options().length() > 0
        ? hint + " 'options' lists the first values it offers." : hint;
  }

  static NeoResponse build(NeoReferenceSelectorValidation.RefusedReference refused) {
    try {
      JSONObject error = new JSONObject();
      error.put(NeoCrudHandler.KEY_STATUS, STATUS_UNPROCESSABLE);
      error.put(NeoCrudHandler.KEY_ERROR, ERROR_CODE);
      error.put(NeoCrudHandler.KEY_DETAIL, detail(refused));
      error.put(NeoCrudHandler.KEY_FIELD, refused.fieldName());
      error.put("value", refused.value() == null ? JSONObject.NULL : refused.value());
      error.put(NeoCrudHandler.KEY_HINT, hint(refused));
      if (refused.options() != null && refused.options().length() > 0) {
        error.put(KEY_OPTIONS, refused.options());
      }
      if (refused.isVerified()) {
        addUserMessage(error, refused);
      }
      error.put(NeoCrudHandler.KEY_SEE_ALSO, "docs(topic:\"creating records\")");
      return NeoResponse.error(STATUS_UNPROCESSABLE, error);
    } catch (Exception e) {
      log.warn("Could not build {} body: {}", ERROR_CODE, e.getMessage());
      return NeoResponse.error(STATUS_UNPROCESSABLE, ERROR_CODE);
    }
  }

  /**
   * The identity of the sentence the SPA shows in the user's language (ETP-6510). {@code detail}
   * stays as is: integrators read the field and the id from it.
   */
  private static void addUserMessage(JSONObject error,
      NeoReferenceSelectorValidation.RefusedReference refused) throws JSONException {
    error.put(NeoErrorResponses.KEY_MESSAGE_KEYS,
        new JSONArray(Arrays.asList(MESSAGE_KEY, MESSAGE_KEY_UNNAMED)));
    String name = recordName(refused);
    if (name != null) {
      error.put(NeoProcessService.MESSAGE_PARAMS, new JSONObject().put("name", name));
    }
  }

  /**
   * The refused record's identifier, or {@code null} when the user cannot read it or it says
   * nothing. The organization is checked here: NEO runs in admin mode, which skips it.
   */
  private static String recordName(NeoReferenceSelectorValidation.RefusedReference refused) {
    try {
      BaseOBObject row = OBDal.getInstance().get(refused.targetEntityName(), refused.value());
      if (row == null || !isInReadableOrganization(row)) {
        return null;
      }
      String name = StringUtils.trimToNull(row.getIdentifier());
      return StringUtils.equals(name, refused.value()) ? null : name;
    } catch (RuntimeException e) {
      log.debug("Refused record left unnamed: {}", e.getMessage());
      return null;
    }
  }

  private static boolean isInReadableOrganization(BaseOBObject row) {
    return !(row instanceof OrganizationEnabled) || ArrayUtils.contains(
        OBContext.getOBContext().getReadableOrganizations(),
        ((OrganizationEnabled) row).getOrganization().getId());
  }
}
