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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The shared secret that restricts {@code /roadmap} and {@code /code-search} to the AI BFF (the endpoint-level
 * behaviour, 403 and 404, is in {@code SupportConversationsServletTest}).
 *
 * @covers com.etendoerp.go.support.SupportBffAuth
 */
class SupportBffAuthTest {

  @Test
  @DisplayName("Only the exact secret matches; a missing, blank, shorter or longer one does not, and no configured secret matches nothing")
  void matchesOnlyTheExactSecret() {
    assertTrue(SupportBffAuth.matches("s3cr3t-value", "s3cr3t-value"));
    assertFalse(SupportBffAuth.matches("s3cr3t-value", null));
    assertFalse(SupportBffAuth.matches("s3cr3t-value", ""));
    assertFalse(SupportBffAuth.matches("s3cr3t-value", "s3cr3t-valu"));
    assertFalse(SupportBffAuth.matches("s3cr3t-value", "s3cr3t-value "));
    assertFalse(SupportBffAuth.matches("s3cr3t-value", "S3CR3T-VALUE"));
    assertFalse(SupportBffAuth.matches(null, "x"));
    assertFalse(SupportBffAuth.matches("", ""));
    assertFalse(SupportBffAuth.matches("  ", "  "));
  }
}
