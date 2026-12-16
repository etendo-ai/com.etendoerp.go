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
package com.etendoerp.go.mcp;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Call-site guard: {@code etendo_list} settles the {@code orderBy} through {@link McpSortResolver}
 * (an unknown field is a 422, not a 500 or an unsorted page) and then adds the id tie-break.
 *
 * <p>{@code handleList} is private and needs a live DAL and {@code DefaultJsonDataService} before
 * it reaches the sort (see {@code McpListTabWhereCallSiteTest}), so the wiring is guarded on the
 * source; the resolver and the tie-break have behavioural tests of their own
 * ({@code McpSortResolverTest}, {@code McpQuerySupportOrderTest}).</p>
 *
 * @covers com.etendoerp.go.mcp.McpToolRouter
 */
@DisplayName("The MCP list resolves its orderBy before core reads it")
class McpListSortCallSiteTest {

  /** The resolved order, wrapped by the tie-break, is what core receives as the sort. */
  private static final Pattern RESOLVED_THEN_TIE_BROKEN = Pattern.compile(
      "SORTBY_PARAMETER\\s*,\\s*McpQuerySupport\\s*\\.\\s*withIdTieBreak\\s*\\(\\s*sortBy\\s*\\)");

  private static final Pattern RESOLVER_CALL = Pattern.compile(
      "McpSortResolver\\s*\\.\\s*resolve\\s*\\(\\s*orderBy\\s*,");

  private static String listBody() {
    return McpSourceScanner.methodBody(
        McpSourceScanner.read("com/etendoerp/go/mcp/McpToolRouter.java"), "handleList");
  }

  @Test
  @DisplayName("handleList resolves the orderBy through McpSortResolver")
  void listResolvesTheOrderBy() {
    assertTrue(RESOLVER_CALL.matcher(listBody()).find(),
        "handleList no longer calls McpSortResolver.resolve(orderBy, ...): an unknown sort field"
            + " would reach core again as a 500 or a silently unsorted page.");
  }

  @Test
  @DisplayName("the resolved order, with the id tie-break, is the sort core receives")
  void listSortsByTheResolvedOrderWithTheTieBreak() {
    assertTrue(RESOLVED_THEN_TIE_BROKEN.matcher(listBody()).find(),
        "handleList must pass McpQuerySupport.withIdTieBreak(sortBy), the resolved order, as"
            + " _sortBy: the caller's raw orderBy would skip the resolution.");
  }
}
