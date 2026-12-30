/*
 *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance
 * with the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import java.util.regex.Pattern;

/**
 * The period codes a fiscal model accepts, as the declarations store them and the app sends them
 * ({@code fiscalPeriods.js}). Each {@link AbstractFiscalHandler} declares its own in
 * {@link AbstractFiscalHandler#periodCodes}; {@link AbstractFiscalHandler#handle} answers anything
 * else with a 400 before computing. Only the canonical codes are accepted: {@code 1} or {@code 4T}
 * would not match the stored declaration of the same period.
 */
enum FiscalPeriodCodes {

  /** {@code T1}-{@code T4} and {@code 01}-{@code 12}. */
  QUARTER_OR_MONTH("T[1-4]|0[1-9]|1[0-2]", "ETGO_FiscalPeriodInvalid"),
  /** {@value AbstractFiscalHandler#ANNUAL_PERIOD}, the whole exercise. */
  ANNUAL(AbstractFiscalHandler.ANNUAL_PERIOD, "ETGO_FiscalPeriodNotAnnual");

  private final Pattern pattern;
  private final String refusalKey;

  FiscalPeriodCodes(String regex, String refusalKey) {
    this.pattern = Pattern.compile(regex);
    this.refusalKey = refusalKey;
  }

  boolean accepts(String period) {
    return pattern.matcher(period).matches();
  }

  /** The refusal, in the request language, naming the codes that are accepted. */
  String refusalText() {
    return NeoMessageText.catalogText(refusalKey);
  }
}
