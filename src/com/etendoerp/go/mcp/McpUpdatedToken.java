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

import java.util.List;

import org.apache.commons.lang3.StringUtils;

import com.etendoerp.go.schemaforge.util.NeoRecordVersion;

/**
 * ETP-5073 / ETP-6561: the {@code updated} argument of {@code etendo_update}. Refuses a missing
 * token (422 missing argument) or one that is not a timestamp (422 naming the field: an agent that
 * never read the record invents one), before any spec, guard or DAL work. The REST twin is
 * {@code NeoCrudHandler#validateUpdateRequest}.
 */
final class McpUpdatedToken {

  private McpUpdatedToken() {
    // utility class
  }

  static void require(String updated) {
    String field = McpConstants.PARAM_UPDATED;
    if (StringUtils.isBlank(updated) || "null".equals(updated)) {
      throw McpRoutingException.missingArgument("Missing required argument: " + field, field);
    }
    if (!NeoRecordVersion.isWellFormedToken(updated)) {
      throw new McpRoutingException("'" + field + "' is not a timestamp. Send the '" + field
          + "' value of the record exactly as etendo_get returned it. Nothing was written.",
          McpConstants.STATUS_UNPROCESSABLE, McpConstants.ERROR_VALIDATION, field, List.of(),
          "Call etendo_get for this record and retry with its '" + field
              + "' value, unmodified. Never invent or reformat it.",
          McpConstants.SEE_ALSO_WRITING);
    }
  }
}
