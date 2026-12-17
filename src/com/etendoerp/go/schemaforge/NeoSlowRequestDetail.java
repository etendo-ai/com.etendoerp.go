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
 * All portions are Copyright (C) 2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import javax.servlet.http.HttpServletRequest;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.etendoerp.go.common.LogSafe;
import com.etendoerp.go.common.RequestTimingFilter;

/**
 * Summary of a NEO REST request for the slow-request detail line (ETP-6750): method, spec and entity
 * of the route and, for a CRUD delete, the time spent in core's {@code remove}. Never the record
 * id, the action, the query string or the body.
 */
final class NeoSlowRequestDetail {

  private static final Logger log = LogManager.getLogger(NeoSlowRequestDetail.class);

  /** {@link NeoContext} attribute: milliseconds spent in {@code DefaultJsonDataService.remove}. */
  static final String REMOVE_MILLIS_ATTRIBUTE = NeoSlowRequestDetail.class.getName()
      + ".removeMillis";

  private static final int MAX_VALUE = 64;

  private NeoSlowRequestDetail() {
  }

  /** Observability only: a failure here must never change the answer of the request. */
  static void publishRoute(HttpServletRequest request, String method, String spec,
      String entity) {
    try {
      StringBuilder detail = new StringBuilder("neo method=")
          .append(LogSafe.sanitize(method, MAX_VALUE)).append(" spec=")
          .append(LogSafe.sanitize(spec, MAX_VALUE));
      if (StringUtils.isNotBlank(entity)) {
        detail.append(" entity=").append(LogSafe.sanitize(entity, MAX_VALUE));
      }
      request.setAttribute(RequestTimingFilter.SLOW_REQUEST_DETAIL_LINE_ATTRIBUTE,
          detail.toString());
    } catch (RuntimeException e) {
      log.debug("Could not publish the NEO slow-request detail", e);
    }
  }

  /** Adds {@code remove=<ms>ms} when the context recorded the time of a core remove. */
  static void appendRemoveTiming(HttpServletRequest request, NeoContext context) {
    try {
      Object millis = context == null ? null : context.getAttribute(REMOVE_MILLIS_ATTRIBUTE);
      Object detail = request.getAttribute(RequestTimingFilter.SLOW_REQUEST_DETAIL_LINE_ATTRIBUTE);
      if (millis instanceof Long && detail instanceof String) {
        request.setAttribute(RequestTimingFilter.SLOW_REQUEST_DETAIL_LINE_ATTRIBUTE,
            detail + " remove=" + millis + "ms");
      }
    } catch (RuntimeException e) {
      log.debug("Could not append the remove timing to the NEO slow-request detail", e);
    }
  }
}
