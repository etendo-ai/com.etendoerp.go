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

/**
 * ETP-6583 — the tool set a connection asked for through the {@code profile} query parameter of the
 * MCP URL. The connector listed in the Claude and ChatGPT directories points at
 * {@code /mcp?profile=directory}: only the tools those directories have approved. Without the
 * parameter (or with any other value) the full set is offered, as before.
 *
 * <p>The {@code directory} profile leaves out {@code etendo_routine}: one tool that runs reads and
 * writes of any kind, the pattern both directories refuse. Everything that mentions it (the tool
 * list, {@code etendo_how_to}, the {@code etendo_batch} description, the router) reads
 * {@link #routinesOffered()}, so the routine is neither listed, described nor routed. Adding a tool
 * to this profile changes the listed connector, which the directories must review again. Outside
 * the profile the routine still follows its {@code mcp-routines} flag ({@link McpRoutinesFlag}).
 *
 * <p>Set and cleared by {@code McpServlet.doPost} around the whole request, so every tool call it
 * makes, routine steps included, sees the same profile. Servlet threads are pooled: an uncleared
 * value would leak into another connection's request.
 */
public final class McpToolProfile {

  /** Query parameter of the MCP URL that selects the profile. */
  public static final String PARAM = "profile";
  /** The connector listed in the Claude and ChatGPT directories. */
  public static final String DIRECTORY = "directory";

  private static final ThreadLocal<Boolean> CURRENT_DIRECTORY = new ThreadLocal<>();

  private McpToolProfile() {
  }

  /**
   * Bind the profile of the request running on this thread.
   *
   * @param profile the value of the {@link #PARAM} query parameter, or {@code null}
   */
  public static void enter(String profile) {
    if (DIRECTORY.equals(profile)) {
      CURRENT_DIRECTORY.set(Boolean.TRUE);
    } else {
      CURRENT_DIRECTORY.remove();
    }
  }

  /** Clear the profile bound by {@link #enter(String)}. */
  public static void clear() {
    CURRENT_DIRECTORY.remove();
  }

  /**
   * Whether {@code etendo_routine} is offered to the request running on this thread.
   *
   * @return {@code false} under the {@link #DIRECTORY} profile; otherwise what the
   *     {@code mcp-routines} flag says for the caller's account
   */
  public static boolean routinesOffered() {
    return !isDirectory() && McpRoutinesFlag.isEnabled();
  }

  /**
   * Whether the request running on this thread came through the directory connector.
   *
   * @return {@code true} only under the {@link #DIRECTORY} profile
   */
  public static boolean isDirectory() {
    return Boolean.TRUE.equals(CURRENT_DIRECTORY.get());
  }
}
