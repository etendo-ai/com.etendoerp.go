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

package com.etendoerp.go.rest;

import java.util.function.Supplier;

/**
 * Marks the current thread as running a send of the server's own transactional sender (ETP-6784).
 *
 * <p>The company-invitation contract and the account-link contracts that take their link from the
 * command accept it only inside this scope. They are registered in the same registry the
 * {@code /sws/neo/email-contracts/{contract}/send} endpoint dispatches to, so without this marker
 * a signed-in tenant user could send them with a link of their own. The marker is set by
 * {@code TransactionalAuthEmailSender} alone, which builds the link server side.
 */
public final class ServerEmailScope {

  private static final ThreadLocal<Boolean> ACTIVE = new ThreadLocal<>();

  private ServerEmailScope() {
  }

  /**
   * @return {@code true} while {@link #call} is running on this thread
   */
  public static boolean isActive() {
    return Boolean.TRUE.equals(ACTIVE.get());
  }

  static <T> T call(Supplier<T> body) {
    ACTIVE.set(Boolean.TRUE);
    try {
      return body.get();
    } finally {
      ACTIVE.remove();
    }
  }
}
