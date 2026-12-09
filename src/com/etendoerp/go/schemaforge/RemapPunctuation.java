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

/**
 * Punctuation rules of {@link ClassicMessageRemap}: how a closing punctuation mark of a template
 * and a provider text that already ends in one are put together without doubling it.
 */
final class RemapPunctuation {

  private RemapPunctuation() {
  }

  /**
   * An argument that already ends in a period (provider text such as "Please try again later.")
   * followed by the period of the GO sentence reads "later..": the doubled period is collapsed to
   * one, only where it occurs right after such an argument (ETP-6500).
   */
  static String collapseDoubledPeriod(String text, Object[] args) {
    String result = text;
    for (Object arg : args) {
      String value = String.valueOf(arg);
      if (value.length() > 1 && value.endsWith(".") && !value.endsWith("..")) {
        result = result.replace(value + ".", value);
      }
    }
    return result;
  }

  /**
   * A template that closes with a single punctuation mark after its last placeholder ({@code
   * "Error: %2."}) matches that mark at the FIRST one after the argument, which cuts a provider
   * text that itself ends in the same mark ({@code "Timeout.."}: argument {@code Timeout}, one
   * period left over). When the mark repeats right away the closing one is the LAST of the run,
   * so the argument keeps the provider's own (ETP-6500). Any other closing fragment is returned
   * as found.
   */
  static int lastOfClosingPunctuationRun(String normalized, String literal, int at) {
    if (literal.length() != 1 || Character.isLetterOrDigit(literal.charAt(0))) {
      return at;
    }
    int result = at;
    while (result + 1 < normalized.length() && normalized.charAt(result + 1) == literal.charAt(0)) {
      result++;
    }
    return result;
  }
}
