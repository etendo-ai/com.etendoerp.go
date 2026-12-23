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

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.openbravo.base.exception.OBException;
import org.openbravo.module.taxreportlauncher.Exception.OBTL_Exception;

/** Builds and reads the exceptions of a fiscal dispatch, for {@link AbstractFiscalHandler}. */
final class FiscalDispatchErrors {

  /** HTTP status of a business validation: the request is well-formed, the data is not valid. */
  static final int SC_VALIDATION = 422;

  private static final Pattern MESSAGE_KEY = Pattern.compile("@\\w+@");

  private FiscalDispatchErrors() {
  }

  /**
   * The validation of a quarter or month without periods in the fiscal calendar. The organization
   * id goes only in its cause, which {@link #describe} logs in the same line and is never sent.
   * An incomplete year of an annual declaration is {@link IncompleteFiscalYearException}.
   *
   * @param orgId  the organization, for the log
   * @param year   the fiscal year
   * @param period the period code
   * @return the exception to throw
   */
  static OBTL_Exception noPeriods(String orgId, int year, String period) {
    // An explicit array: with loose strings the call would be text(key, language, args).
    Object[] args = { String.valueOf(year), period };
    OBTL_Exception validation = new OBTL_Exception("Fiscal calendar",
        NeoMessageText.text("ETGO_FiscalPeriodsMissing", args));
    validation.initCause(new OBException(
        "No fiscal periods found for org=" + orgId + " year=" + year + " period=" + period));
    return validation;
  }

  /**
   * The business validation in {@code error}'s cause chain, or {@code null} when there is none or
   * it cannot be told from a failure.
   *
   * <p>The Classic tax reports raise every validation as an {@link OBTL_Exception}, but a few
   * internal failures too (the reflection errors of the Modelo 390). What separates them is that a
   * validation takes its text from {@code AD_Message}: either the message still carries the
   * {@code @key@}, or the report already translated it, and then its title is translated as well.
   * A hard-coded text under the raw {@code @Error@} title is ambiguous and is not reported as a
   * validation.
   *
   * @param error what the dispatch raised
   * @return the validation, or {@code null}
   */
  static OBTL_Exception findValidation(Throwable error) {
    int index = ExceptionUtils.indexOfType(error, OBTL_Exception.class);
    if (index < 0) {
      return null;
    }
    OBTL_Exception candidate = (OBTL_Exception) ExceptionUtils.getThrowables(error)[index];
    String message = StringUtils.defaultString(candidate.getMessage());
    boolean hasKey = MESSAGE_KEY.matcher(message).find();
    boolean alreadyTranslated = StringUtils.isNoneBlank(message, candidate.getTitle())
        && !candidate.getTitle().contains("@");
    return hasKey || alreadyTranslated ? candidate : null;
  }

  /**
   * Class and message of {@code error}, plus those of its root cause when it is another one, in a
   * single line: the log collector keeps only the first line of an event, not the stack trace.
   * Our own {@link FiscalHandlerException} wrapper is skipped.
   *
   * @param error the exception to describe
   * @return the one-line description
   */
  static String describe(Throwable error) {
    Throwable cause = error instanceof FiscalHandlerException && error.getCause() != null
        ? error.getCause() : error;
    Throwable root = ExceptionUtils.getRootCause(cause);
    String text = oneLine(cause);
    return root == null || root == cause ? text : text + " | root cause: " + oneLine(root);
  }

  private static String oneLine(Throwable t) {
    return StringUtils.normalizeSpace(t.getClass().getName() + ": " + t.getMessage());
  }
}
