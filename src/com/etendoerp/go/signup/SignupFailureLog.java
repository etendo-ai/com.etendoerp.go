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

package com.etendoerp.go.signup;

import java.util.regex.Pattern;

import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;

/**
 * ETP-6959 — what the log says about a signup API call that ended in {@code SIGNUP_SERVER_ERROR}.
 *
 * <p>Production's log aggregator keeps only the first line of an error, not its stack trace, so
 * that line has to tell on its own which operation failed, with what and where. It must carry no
 * personal data: ids are templated out of the route, and exception messages are left out because
 * they can quote a value (a unique constraint violation quotes the email). Kept out of
 * {@link SignupApiServlet} so the servlet stays within its method budget.
 */
final class SignupFailureLog {

  private static final Pattern ID = Pattern.compile("[0-9A-Fa-f]{32}");
  private static final String OWN_CODE = "com.etendoerp.";
  private static final String UNKNOWN = "unknown";

  private SignupFailureLog() {
  }

  /**
   * Describes a failed call in one line, without personal data.
   *
   * @param method the HTTP method, or null when the call failed before it was read
   * @param path the path inside the API, or null when the call failed before it was read
   * @param channel the channel of the caller's key, or null when it was not resolved
   * @param failure what the call failed with
   * @return the {@code name=value} pairs that identify the failure
   */
  static String describe(String method, String path, String channel, Throwable failure) {
    Throwable root = ObjectUtils.defaultIfNull(ExceptionUtils.getRootCause(failure), failure);
    return "method=" + method + " route=" + routeTemplate(path) + " channel=" + channel
        + " exception=" + failure.getClass().getName() + " rootCause=" + root.getClass().getName()
        + " at=" + origin(root);
  }

  /**
   * The route with each id replaced by {@code {id}}.
   *
   * @param path the path inside the API, without query string; may be null
   * @return the templated route, empty when there is no path
   */
  static String routeTemplate(String path) {
    return ID.matcher(StringUtils.defaultString(path)).replaceAll("{id}");
  }

  /**
   * The innermost Etendo module call the failure went through: the frames above it belong to
   * Hibernate, the JDBC driver or the JDK and are the same for every operation.
   *
   * @param failure the root cause
   * @return {@code Class.method:line}, or {@code unknown} when no such call is in its trace
   */
  static String origin(Throwable failure) {
    for (StackTraceElement frame : failure.getStackTrace()) {
      if (frame.getClassName().startsWith(OWN_CODE)) {
        return StringUtils.substringAfterLast(frame.getClassName(), ".") + "."
            + frame.getMethodName() + ":" + frame.getLineNumber();
      }
    }
    return UNKNOWN;
  }
}
