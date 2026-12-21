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


package com.etendoerp.go.support;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Server-to-server guard of the endpoints that return internal knowledge (open work of the product, code):
 * {@code /roadmap} and {@code /code-search}. They are called by the AI BFF with the user's own credential, but
 * that credential is also the browser's, so on its own it would let any customer with the flag call them
 * directly. They therefore also require the shared secret {@code ETGO_SUPPORT_BFF_SECRET} (property
 * {@code support.bff.secret}) in the header {@value #HEADER}, which only the BFF has.
 * <ul>
 * <li>Secret not configured: the endpoint does not exist ({@code 404}).</li>
 * <li>Header missing or different: {@code 403} (compared in constant time).</li>
 * </ul>
 */
final class SupportBffAuth {

  private static final Logger log = LogManager.getLogger(SupportBffAuth.class);

  static final String HEADER = "X-Support-Bff-Secret";

  private SupportBffAuth() {
  }

  /** Constant-time comparison of the secret the request carries with the configured one. */
  static boolean matches(String configured, String presented) {
    if (configured == null || configured.isBlank() || presented == null) {
      return false;
    }
    return MessageDigest.isEqual(configured.getBytes(StandardCharsets.UTF_8),
        presented.getBytes(StandardCharsets.UTF_8));
  }

  /**
   * Checks the request; writes the refusal and returns false when it must not be served.
   *
   * @param endpoint the endpoint's name, for the error and the log (never the secret)
   */
  static boolean allow(HttpServletRequest request, HttpServletResponse response, SupportDiagnosticsConfig config,
      String endpoint) throws IOException {
    if (config == null || !config.bffSecretConfigured()) {
      log.warn("Support {} refused: {} is not configured", endpoint, SupportDiagnosticsConfig.ENV_BFF_SECRET);
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_NOT_FOUND,
          SupportConversationsServlet.MSG_UNKNOWN_ENDPOINT + endpoint);
      return false;
    }
    if (!matches(config.bffSecret, request.getHeader(HEADER))) {
      log.warn("Support {} refused: missing or wrong {}", endpoint, HEADER);
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_FORBIDDEN, "Forbidden");
      return false;
    }
    return true;
  }
}
