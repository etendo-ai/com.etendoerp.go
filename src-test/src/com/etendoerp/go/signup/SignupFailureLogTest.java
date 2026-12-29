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

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * The line that describes a signup API server error (ETP-6959).
 *
 * @covers com.etendoerp.go.signup.SignupFailureLog
 */
class SignupFailureLogTest {

  private static final String ID = "0123456789ABCDEF0123456789abcdef";

  private static <T extends Throwable> T thrownAt(T failure, StackTraceElement... trace) {
    failure.setStackTrace(trace);
    return failure;
  }

  private static StackTraceElement frame(String type, String method, int line) {
    return new StackTraceElement(type, method, "Source.java", line);
  }

  @Test
  void theRouteKeepsItsShapeButNoId() {
    assertEquals("/accounts/{id}/access-grants/{id}",
        SignupFailureLog.routeTemplate("/accounts/" + ID + "/access-grants/" + ID));
    assertEquals("/groups/beta/accounts/{id}",
        SignupFailureLog.routeTemplate("/groups/beta/accounts/" + ID));
    assertEquals("/accounts", SignupFailureLog.routeTemplate("/accounts"));
    assertEquals("", SignupFailureLog.routeTemplate(null));
  }

  @Test
  void theFailureIsDescribedByItsRootCauseAndTheInnermostOwnCall() {
    Throwable root = thrownAt(new IllegalArgumentException("ana@empresa.es already exists"),
        frame("org.postgresql.Driver", "execute", 10),
        frame("com.etendoerp.go.rest.SignupAccountService", "retry", 214),
        frame("com.etendoerp.go.signup.SignupApiServlet", "service", 180));
    Throwable failure = thrownAt(new IllegalStateException("wrapped", root),
        frame("com.etendoerp.go.signup.SignupApiServlet", "service", 180));

    assertEquals("method=POST route=/accounts/{id}/retry channel=web"
        + " exception=java.lang.IllegalStateException"
        + " rootCause=java.lang.IllegalArgumentException at=SignupAccountService.retry:214",
        SignupFailureLog.describe("POST", "/accounts/" + ID + "/retry", "web", failure));
  }

  @Test
  void aFailureBeforeRoutingAndWithoutOwnCallsIsStillDescribed() {
    Throwable failure = thrownAt(new IllegalStateException("x"),
        frame("org.apache.catalina.connector.Request", "getHeader", 1));

    assertEquals("method=null route= channel=null exception=java.lang.IllegalStateException"
        + " rootCause=java.lang.IllegalStateException at=unknown",
        SignupFailureLog.describe(null, null, null, failure));
  }
}
