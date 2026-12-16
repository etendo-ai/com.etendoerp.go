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

import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.base.exception.OBException;

import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoErrorResponses;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.NeoWriteContribution;
import com.etendoerp.go.schemaforge.NeoWriteContributor;

/**
 * ETP-6584: a record and its custom field values in one write, through the generic {@link NeoWriteContributor}
 * hook. A REST write ({@code POST}, {@code PUT}, {@code PATCH}) of the header entity of a window that accepts custom
 * fields may carry, next to the record's fields:
 * <ul>
 *   <li>{@value CustomFieldValuesPayload#FIELD_VALUES}: {@code {"<definitionId>": value | null}}, written after the
 *       record by {@link AttributeRecordValues#write} (same merge, types, lock and mandatory rules as the app);</li>
 *   <li>{@value CustomFieldValuesPayload#FIELD_VERSION}: the version the caller read
 *       ({@link CustomFieldValuesPayload#currentVersion}); a different current version answers 409
 *       {@code stale_record} and nothing is written;</li>
 * </ul>
 * and {@code ?attrValues=true} returns the written record with its custom fields
 * ({@link CustomFieldValuesPayload}). The record write and the values commit or roll back together.
 *
 * <p>Refusals before anything is written: the flag off (403 {@code feature_disabled}), another entity or a window
 * outside the allowlist (422 {@code custom_fields_window_not_allowed}), values that are not an object (400
 * {@code custom_fields_invalid_request}). The values members are never left for the record write: an entity that
 * cannot take them refuses them instead of dropping them in silence.</p>
 */
@Dependent
public class CustomFieldsWriteContributor implements NeoWriteContributor {

  @Override
  public NeoWriteContribution claim(NeoContext context) {
    JSONObject body = context.getRequestBody();
    boolean hasValues = body.has(CustomFieldValuesPayload.FIELD_VALUES);
    boolean hasVersion = body.has(CustomFieldValuesPayload.FIELD_VERSION);
    boolean enrich = CustomFieldValuesPayload.requested(context);
    if (!hasValues && !hasVersion && !enrich) {
      return null;
    }
    Object values = body.remove(CustomFieldValuesPayload.FIELD_VALUES);
    Object version = body.remove(CustomFieldValuesPayload.FIELD_VERSION);
    return new Contribution(hasValues, values, hasVersion ? version : null, enrich);
  }

  /** One claimed write. */
  static final class Contribution implements NeoWriteContribution {
    private final boolean hasValues;
    private final Object values;
    private final Object version;
    private final boolean enrich;
    /** Whether the version is checked after the record write; cleared when it cannot be stale. */
    private boolean checksVersion;

    Contribution(boolean hasValues, Object values, Object version, boolean enrich) {
      this.hasValues = hasValues;
      this.values = values;
      this.version = version;
      this.enrich = enrich;
      this.checksVersion = version != null;
    }

    @Override
    public boolean needsTransaction() {
      return hasValues || checksVersion;
    }

    /**
     * Refuses what cannot be written, then decides whether the version check is needed. The public API sends the
     * version on every write of a window that opts in, with or without values. When the write carries no values and
     * the window has no active definition, the version cannot be stale (there is no value to overwrite): the check
     * is dropped, so the write needs no transaction of its own and runs in core's, exactly as a write without
     * custom fields does. A definition activated between this check and the write is harmless for the same reason:
     * a write without values does not touch values.
     */
    @Override
    public NeoResponse beforeWrite(NeoContext context) {
      if (!hasValues && version == null) {
        return null;
      }
      if (!CustomFieldTargets.isHeaderRequest(context)) {
        return CustomFieldTargets.windowNotAllowed(CustomFieldTargets.HTTP_UNPROCESSABLE);
      }
      if (!CustomFieldsFlag.isEnabled()) {
        return CustomFieldsFlag.featureDisabled();
      }
      if (hasValues && !(values instanceof JSONObject)) {
        return AttributeRecordValues.invalidRecordWrite();
      }
      if (!hasValues && CustomFieldValuesPayload.matchesWindowWithoutDefinitions(
          context.getSfEntity().getETGOSFSpec(), version)) {
        checksVersion = false;
      }
      return null;
    }

    /**
     * The version check runs after the record write, which already refused a record that does not exist or cannot
     * be read (and a stale {@code updated}): so a stale version never reveals another tenant's record. The record
     * write does not touch values, so their version is still the one before the request.
     */
    @Override
    public NeoResponse afterWrite(NeoContext context, String recordId) {
      if (checksVersion && recordId != null
          && !String.valueOf(version).equals(CustomFieldValuesPayload.currentVersion(
              context.getSfEntity().getETGOSFSpec(), recordId))) {
        return NeoErrorResponses.staleRecordConflict();
      }
      if (!hasValues) {
        return null;
      }
      try {
        JSONObject body = new JSONObject();
        body.put(AttributeRecordValues.SPEC_PARAM, context.getSpecName());
        body.put(AttributeRecordValues.RECORD_ID, recordId);
        body.put(AttributeRecordValues.VALUES, values);
        NeoResponse written = AttributeRecordValues.write(body);
        int status = written.getHttpStatus();
        return status >= 200 && status < 300 ? null : written;
      } catch (JSONException e) {
        throw new OBException("Could not build the custom fields write", e);
      }
    }

    @Override
    public NeoResponse enrich(NeoContext context, NeoResponse response) {
      return enrich ? CustomFieldValuesPayload.attach(context, response) : response;
    }
  }
}
