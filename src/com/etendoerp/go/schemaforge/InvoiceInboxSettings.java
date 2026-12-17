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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.etendoerp.go.common.GoRuntimeProperties;

/**
 * ETP-6615 — the two knobs of the invoice inbox worker, read from the deployment configuration
 * ({@code Openbravo.properties}, a JVM system property or an environment variable, in that order of
 * precedence, see {@link GoRuntimeProperties}). Both are read ONCE, when the worker is created (the
 * first upload or sweep after the JVM starts), so a change needs a Tomcat restart.
 *
 * <p>A value that is not a whole number, or is outside its range, is ignored with a warning and the
 * default applies: a typo must never stop the inbox or open it to an absurd value. The default is 4 workers (was 2 before ETP-6615)
 * and a 90 s OCR budget.</p>
 */
final class InvoiceInboxSettings {

  /** {@code Openbravo.properties} key: how many documents the worker reads at the same time. */
  static final String PROP_WORKERS = "etendo.go.invoiceinbox.workers";
  static final String ENV_WORKERS = "ETGO_INVOICEINBOX_WORKERS";
  static final int DEFAULT_WORKERS = 4;
  static final int MIN_WORKERS = 1;
  static final int MAX_WORKERS = 16;

  /** {@code Openbravo.properties} key: the time one OCR call (upload plus tool run) may take, in seconds. */
  static final String PROP_OCR_BUDGET_SECONDS = "etendo.go.invoiceinbox.ocr.budgetSeconds";
  static final String ENV_OCR_BUDGET_SECONDS = "ETGO_INVOICEINBOX_OCR_BUDGET_SECONDS";
  static final int DEFAULT_OCR_BUDGET_SECONDS = 90;
  static final int MIN_OCR_BUDGET_SECONDS = 20;
  static final int MAX_OCR_BUDGET_SECONDS = 300;

  private static final Logger log = LogManager.getLogger(InvoiceInboxSettings.class);

  private InvoiceInboxSettings() {
  }

  /** Worker threads of the inbox, {@value #MIN_WORKERS} to {@value #MAX_WORKERS}, default {@value #DEFAULT_WORKERS}. */
  static int workers() {
    return read(PROP_WORKERS, ENV_WORKERS, DEFAULT_WORKERS, MIN_WORKERS, MAX_WORKERS);
  }

  /** Time budget of one OCR call, in seconds, 20 to 300, default 90. */
  static int ocrBudgetSeconds() {
    return read(PROP_OCR_BUDGET_SECONDS, ENV_OCR_BUDGET_SECONDS, DEFAULT_OCR_BUDGET_SECONDS,
        MIN_OCR_BUDGET_SECONDS, MAX_OCR_BUDGET_SECONDS);
  }

  private static int read(String property, String env, int fallback, int min, int max) {
    return parse(property, GoRuntimeProperties.readValue(property, env, null), fallback, min, max);
  }

  /**
   * Validates a raw setting.
   *
   * @param property the key, for the warning
   * @param raw      the configured text, {@code null} when unset
   * @param fallback the default
   * @param min      the lowest accepted value
   * @param max      the highest accepted value
   * @return the value, or {@code fallback} when unset, not a whole number or out of range
   */
  static int parse(String property, String raw, int fallback, int min, int max) {
    if (raw == null) {
      return fallback;
    }
    try {
      int value = Integer.parseInt(raw.trim());
      if (value >= min && value <= max) {
        return value;
      }
    } catch (NumberFormatException e) {
      log.debug("Invoice inbox: {} is not a whole number", property);
    }
    log.warn("Invoice inbox: {}='{}' is not a whole number between {} and {}; using the default {}",
        property, raw, min, max, fallback);
    return fallback;
  }
}
