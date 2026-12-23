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

import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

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
    boolean alreadyTranslated = StringUtils.isNotBlank(message) && hasTranslatedTitle(candidate);
    return hasKey || alreadyTranslated ? candidate : null;
  }

  /**
   * Class and message of {@code error}, plus those of its root cause when it is another one, in a
   * single line: the log collector keeps only the first line of an event, not the stack trace.
   * Our own {@link FiscalHandlerException} wrapper is skipped.
   *
   * <p>Only the first line of each message is taken: the following ones (e.g. the detail of a
   * database error) can carry the data of the record. The text of a report validation can carry it
   * too, see {@link #loggableText}.
   *
   * @param error the exception to describe
   * @return the one-line description
   */
  static String describe(Throwable error) {
    Throwable cause = error instanceof FiscalHandlerException && error.getCause() != null
        ? error.getCause() : error;
    Throwable root = ExceptionUtils.getRootCause(cause);
    String text = firstLine(cause);
    return root == null || root == cause ? text : text + " | root cause: " + firstLine(root);
  }

  private static String firstLine(Throwable t) {
    String message = StringUtils.defaultString(t.getMessage());
    // A wrapper built from its cause repeats the cause's message.
    for (Throwable inChain : ExceptionUtils.getThrowables(t)) {
      if (inChain instanceof OBTL_Exception) {
        message = StringUtils.replace(message, inChain.getMessage(),
            loggableText((OBTL_Exception) inChain));
      }
    }
    String line = StringUtils.substringBefore(message.strip().replace('\r', '\n'), "\n").strip();
    return t.getClass().getName() + (line.isEmpty() ? "" : ": " + line);
  }

  /**
   * The part of a report validation that can go to the first line of the log. The reports append
   * the record's data (a partner's name) to a message key, so only the keys are kept; a text under
   * a raw title may have that data formatted in, so only the title's keys are. A text under an
   * already translated title is kept.
   */
  private static String loggableText(OBTL_Exception e) {
    String keys = keysOf(e.getMessage());
    if (!keys.isEmpty()) {
      return keys;
    }
    return hasTranslatedTitle(e) ? StringUtils.defaultString(e.getMessage())
        : keysOf(e.getTitle());
  }

  private static String keysOf(String text) {
    return MESSAGE_KEY.matcher(StringUtils.defaultString(text)).results().map(MatchResult::group)
        .collect(Collectors.joining(" "));
  }

  private static boolean hasTranslatedTitle(OBTL_Exception e) {
    return StringUtils.isNotBlank(e.getTitle()) && !e.getTitle().contains("@");
  }
}
