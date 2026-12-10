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

package com.etendoerp.go.modulescript;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openbravo.database.ConnectionProvider;
import org.openbravo.modulescript.ModuleScript;

/**
 * Unit tests for {@code EnsureWindowNameTranslationsScript}, the module script that writes the
 * Spanish names of the windows {@code etendo_discover} names by their {@code AD_Window_Trl} row.
 * Compiles the script's real source in memory, as {@code EnsureDocumentStatusTranslationsScriptTest}
 * does (module scripts are not on the test classpath). New file: that test covers a different
 * script.
 *
 * @covers com.etendoerp.go.modulescript.EnsureWindowNameTranslationsScript
 */
class EnsureWindowNameTranslationsScriptTest {

  private static final Path SCRIPTS = Paths.get("src-util", "modulescript", "src", "com",
      "etendoerp", "go", "modulescript");
  private static final String SCRIPT = "EnsureWindowNameTranslationsScript";

  @TempDir
  static Path classesDir;

  private static Path moduleRoot;
  private static ClassLoader loader;

  @BeforeAll
  static void compileScripts() throws Exception {
    Path here = Paths.get("");
    Optional<Path> root = List.of(here, here.resolve(Paths.get("modules", "com.etendoerp.go")))
        .stream()
        .filter(candidate -> Files.isRegularFile(candidate.resolve(SCRIPTS)
            .resolve(SCRIPT + ".java")))
        .findFirst();
    Assumptions.assumeTrue(root.isPresent(),
        () -> "Skipping: com.etendoerp.go module root not found from " + here.toAbsolutePath());
    moduleRoot = root.orElseThrow();
    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    Assumptions.assumeTrue(compiler != null, "Skipping: no system Java compiler (JRE only)");

    int status = compiler.run(null, null, null, "-proc:none", "-encoding", "UTF-8", "-classpath",
        System.getProperty("java.class.path"), "-d", classesDir.toString(),
        moduleRoot.resolve(SCRIPTS).resolve(SCRIPT + ".java").toString(),
        moduleRoot.resolve(SCRIPTS).resolve("EnsureSupportAccessSeedScript.java").toString());
    assertEquals(0, status, "the module scripts must compile");
    loader = new URLClassLoader(new URL[] { classesDir.toUri().toURL() },
        EnsureWindowNameTranslationsScriptTest.class.getClassLoader());
  }

  /** QA CP-11 (ETP-6421): each window gets its Spanish name, and its menu entry the same one. */
  @Test
  void writesTheSpanishNameOfEachWindowAndItsMenuEntry() throws Exception {
    Map<String, List<String>> texts = new HashMap<>();
    ConnectionProvider cp = mock(ConnectionProvider.class);
    when(cp.getPreparedStatement(argThat(sql -> sql != null && sql.startsWith("INSERT"))))
        .thenAnswer(inv -> recording(texts, (String) inv.getArgument(0)));
    when(cp.getPreparedStatement(argThat(sql -> sql != null && sql.startsWith("UPDATE"))))
        .thenReturn(mock(PreparedStatement.class));

    run(cp);

    // Two Spanish languages, so each text twice per table.
    assertEquals(List.of("Bandeja de facturas", "Reglas de matcheo", "Remesas",
        "Bandeja de facturas", "Reglas de matcheo", "Remesas"), texts.get("ad_window_trl"));
    assertEquals(texts.get("ad_window_trl"), texts.get("ad_menu_trl"));
  }

  /** The ids name the windows and menu entries they claim to, in this module's sourcedata. */
  @Test
  void theIdsAreTheWindowsAndMenuEntriesTheScriptNames() throws Exception {
    String windows = sourcedata("AD_WINDOW.xml");
    String menus = sourcedata("AD_MENU.xml");
    assertTrue(windows.contains(
        "<!--81AC659E93504927B459E0CAE80CE923-->  <NAME><![CDATA[Invoice Inbox]]>"));
    assertTrue(windows.contains(
        "<!--24963D64E83B4543A7F6BD248CF944EE-->  <NAME><![CDATA[Match Rule]]>"));
    assertTrue(menus.contains(
        "<!--581A06FAE09540B58D316136EC023B3A-->  <NAME><![CDATA[Invoice Inbox]]>"));
    assertTrue(menus.contains(
        "<!--4D95B441E562435F9409AEC0FD7980C0-->  <NAME><![CDATA[Match Rule]]>"));
  }

  private static PreparedStatement recording(Map<String, List<String>> texts, String sql)
      throws Exception {
    int start = "INSERT INTO ".length();
    String table = sql.substring(start, sql.indexOf(' ', start));
    PreparedStatement ps = mock(PreparedStatement.class);
    doAnswer(inv -> {
      if ((int) inv.getArgument(0) == 1) {
        texts.computeIfAbsent(table, k -> new ArrayList<>()).add(inv.getArgument(1));
      }
      return null;
    }).when(ps).setString(anyInt(), anyString());
    return ps;
  }

  private static String sourcedata(String file) throws Exception {
    return Files.readString(moduleRoot.resolve(Paths.get("src-db", "database", "sourcedata",
        file)), StandardCharsets.UTF_8);
  }

  private static void run(ConnectionProvider cp) throws Exception {
    Class<?> scriptClass = Class.forName("com.etendoerp.go.modulescript." + SCRIPT, true, loader);
    ModuleScript script = (ModuleScript) scriptClass.getDeclaredConstructor().newInstance();
    // getConnectionProvider() returns the cached provider when one is set.
    Field cached = findField(script.getClass(), "cp");
    cached.setAccessible(true);
    cached.set(script, cp);
    script.execute();
  }

  private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
    for (Class<?> current = type; current != null; current = current.getSuperclass()) {
      try {
        return current.getDeclaredField(name);
      } catch (NoSuchFieldException e) {
        // keep looking up the hierarchy
      }
    }
    throw new NoSuchFieldException(name);
  }
}
