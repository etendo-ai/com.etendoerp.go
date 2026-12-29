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
package com.etendoerp.go.common;

import java.util.Collection;

/**
 * Keeps client-supplied names safe and short for a log line (ETP-6698). One whitelist for the
 * slow-request detail and the slow-batch line, so the two cannot drift apart.
 */
public final class LogSafe {

  private static final String JOINER = "+";
  private static final String MORE = "+...";

  private LogSafe() {
  }

  /**
   * Whitelist {@code [A-Za-z0-9/_.:-]}, anything else becomes {@code ?}; cut at {@code max}.
   *
   * @param value
   *     the client-supplied text; {@code null} gives an empty string
   * @param max
   *     the longest result, in characters
   * @return the cleaned, bounded text
   */
  public static String sanitize(String value, int max) {
    if (value == null) {
      return "";
    }
    String clean = value.replaceAll("[^A-Za-z0-9/_.:-]", "?");
    return clean.length() <= max ? clean : clean.substring(0, max);
  }

  /**
   * Joins with {@code +}, showing at most {@code max} names and ending with {@code +...} if more.
   *
   * @param names
   *     the already cleaned names, in the order to show them
   * @param max
   *     how many names to show
   * @return the joined text
   */
  public static String joinBounded(Collection<String> names, int max) {
    StringBuilder out = new StringBuilder();
    int shown = 0;
    for (String name : names) {
      if (shown == max) {
        out.append(MORE);
        break;
      }
      if (shown > 0) {
        out.append(JOINER);
      }
      out.append(name);
      shown++;
    }
    return out.toString();
  }
}
