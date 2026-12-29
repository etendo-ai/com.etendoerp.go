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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.tools.ant.BuildException;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openbravo.base.ExecutionLimitBaseProcess;
import org.openbravo.database.ConnectionProvider;
import org.openbravo.modulescript.ModuleScript;

import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassWriter;

/**
 * Unit tests for {@code EnsureSiiExemptionCausesScript}, the module script that seeds the shared
 * SII exemption causes: the values it sends, what it reports and how it fails, plus the guards that
 * keep those causes from being shipped a second way. What the SQL does to existing rows is covered
 * against a real database by {@link EnsureSiiExemptionCausesScriptIntegrationTest}.
 *
 * <p>Compiles the script's real source in memory, as {@link EnsureLegacyPlanScriptTest} does
 * (module scripts are not on the test classpath).</p>
 *
 * @covers com.etendoerp.go.modulescript.EnsureSiiExemptionCausesScript
 */
class EnsureSiiExemptionCausesScriptTest {

  private static final String SCRIPT = "EnsureSiiExemptionCausesScript";
  private static final Path SCRIPT_RELATIVE = Paths.get("src-util", "modulescript", "src", "com",
      "etendoerp", "go", "modulescript", SCRIPT + ".java");
  private static final Path CLASS_RELATIVE = Paths.get("com", "etendoerp", "go", "modulescript",
      SCRIPT + ".class");
  private static final String TABLE_NAME = "AEATSII_CAUSE_EXEMPTION";
  private static final String TABLE_ID = "FFBE58D7FE6E4B0087C106AFAE7A500C";

  /**
   * Id, key, name and tax type of each cause. Data-fix R61-sii-cause-exemption-dedupe (schema_forge)
   * matches client copies to the System rows on exactly these keys, names and tax types, so a change
   * here needs the same change there.
   */
  private static final List<List<String>> EXPECTED_CAUSES = List.of(
      List.of("F67899BE2D5A41FAA1395B6F0BDA45DB", "E1",
          "Exenta por el artículo 20 de la Ley del IVA", "IVA"),
      List.of("38EEB902E38842A49DA1B7CD10E55E16", "E2",
          "Exenta por el artículo 21 de la Ley del IVA", "IVA"),
      List.of("497304DE9B6E4CC6B44B2DA1A0E27207", "E3",
          "Exenta por el artículo 22 de la Ley del IVA", "IVA"),
      List.of("103EA3AD0A424D7D9A1FB06960FB3BAB", "E4",
          "Exenta por los artículos 23 y 24 de la Ley del IVA", "IVA"),
      List.of("AFF6CD640B954C8AA4DB67C0F46D62D8", "E5",
          "Exenta por el artículo 25 de la Ley del IVA", "IVA"),
      List.of("AE02FDDAFBA745AEB94167E13EEE5521", "E6", "Exenta por otra causa", "IVA"));

  @TempDir
  static Path classesDir;

  private static Path moduleRoot;
  private static Class<?> scriptClass;

  @BeforeAll
  static void compileScript() throws Exception {
    Path here = Paths.get("");
    Optional<Path> root = List.of(here, here.resolve(Paths.get("modules", "com.etendoerp.go")))
        .stream()
        .filter(candidate -> Files.isRegularFile(candidate.resolve(SCRIPT_RELATIVE)))
        .findFirst();
    Assumptions.assumeTrue(root.isPresent(),
        () -> "Skipping: com.etendoerp.go module root not found from " + here.toAbsolutePath());
    moduleRoot = root.orElseThrow();
    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    Assumptions.assumeTrue(compiler != null, "Skipping: no system Java compiler (JRE only)");

    int status = compiler.run(null, null, null, "-proc:none", "-encoding", "UTF-8", "--release",
        "17", "-classpath", System.getProperty("java.class.path"), "-d", classesDir.toString(),
        moduleRoot.resolve(SCRIPT_RELATIVE).toString());
    assertEquals(0, status, SCRIPT + ".java must compile");

    URLClassLoader loader = new URLClassLoader(new URL[] { classesDir.toUri().toURL() },
        EnsureSiiExemptionCausesScriptTest.class.getClassLoader());
    scriptClass = Class.forName("com.etendoerp.go.modulescript." + SCRIPT, true, loader);
  }

  @Test
  void sendsTheSixCausesWithTheValuesTheDataFixesMatchOn() throws Exception {
    List<List<String>> inserts = new ArrayList<>();
    ConnectionProvider cp = mock(ConnectionProvider.class);
    when(cp.getPreparedStatement(constant("INSERT_IF_MISSING_SQL")))
        .thenAnswer(inv -> recordingInsert(inserts));

    assertEquals(6, ensureCauses(cp));

    List<List<String>> expected = new ArrayList<>();
    for (List<String> cause : EXPECTED_CAUSES) {
      List<String> parameters = new ArrayList<>(cause);
      // The guard looks for the same key and the same id that would be inserted.
      parameters.add(cause.get(1));
      parameters.add(cause.get(0));
      expected.add(parameters);
    }
    assertEquals(expected, inserts);
  }

  @Test
  void causesThatAreAlreadyPresentAreNotReportedAsErrors() throws Exception {
    ConnectionProvider cp = providerWithoutInserts(true);

    try (ErrorCapture errors = new ErrorCapture()) {
      assertEquals(0, ensureCauses(cp));
      assertEquals(List.of(), errors.messages);
    }
  }

  @Test
  void aFixedIdTakenByAnotherRowIsLoggedWithItsIdAndCause() throws Exception {
    ConnectionProvider cp = providerWithoutInserts(false);

    try (ErrorCapture errors = new ErrorCapture()) {
      assertEquals(0, ensureCauses(cp));

      assertEquals(EXPECTED_CAUSES.size(), errors.messages.size());
      for (int i = 0; i < EXPECTED_CAUSES.size(); i++) {
        String message = errors.messages.get(i);
        assertTrue(message.contains(EXPECTED_CAUSES.get(i).get(0)), message);
        assertTrue(message.contains("cause " + EXPECTED_CAUSES.get(i).get(1)), message);
      }
    }
  }

  @Test
  void aFailingStatementPropagates() throws Exception {
    SQLException failure = new SQLException("relation does not exist");
    ConnectionProvider cp = failingProvider(failure);

    assertSame(failure, assertThrows(SQLException.class, () -> ensureCauses(cp)));
  }

  @Test
  void executeFailsTheBuildWhenAStatementFails() throws Exception {
    ModuleScript script = (ModuleScript) scriptClass.getDeclaredConstructor().newInstance();
    // getConnectionProvider() returns the cached provider when one is set.
    Field cached = ExecutionLimitBaseProcess.class.getDeclaredField("cp");
    cached.setAccessible(true);
    cached.set(script, failingProvider(new SQLException("relation does not exist")));

    try (ErrorCapture errors = new ErrorCapture()) {
      assertThrows(BuildException.class, script::execute);
      assertEquals(1, errors.messages.size());
      assertTrue(errors.messages.get(0).contains("relation does not exist"),
          errors.messages.get(0));
    }
  }

  @Test
  void theCausesAreNotShippedAsSourcedataOrGoClientSampledata() throws Exception {
    Path sourcedata = moduleRoot.resolve(Paths.get("src-db", "database", "sourcedata"));
    String datasetTables = Files.readString(sourcedata.resolve("AD_DATASET_TABLE.xml"),
        StandardCharsets.UTF_8);
    assertFalse(datasetTables.toUpperCase(Locale.ROOT).contains(TABLE_ID),
        TABLE_NAME + " also holds client rows: as a dataset table, DBSM would treat them as "
            + "module-owned. " + SCRIPT + " seeds the System rows.");
    assertFalse(Files.exists(sourcedata.resolve(TABLE_NAME + ".xml")),
        "update.database does not load " + TABLE_NAME + " sourcedata; " + SCRIPT + " seeds it");
    Path goClient = moduleRoot.resolve(Paths.get("referencedata", "sampledata", "GOClient"));
    assertTrue(Files.isDirectory(goClient), "GOClient sampledata not found: " + goClient);
    assertFalse(Files.exists(goClient.resolve(TABLE_NAME + ".xml")),
        "a GOClient copy would list each cause twice next to the System rows");
  }

  @Test
  void theCommittedClassIsTheCompiledSource() throws Exception {
    Path committed = moduleRoot.resolve(Paths.get("build", "classes")).resolve(CLASS_RELATIVE);
    String recompile = "update.database runs the committed class, not the source: run ./gradlew "
        + "compile.modulescript -Dmodule=com.etendoerp.go and git add -f " + committed;
    assertTrue(Files.isRegularFile(committed), recompile);
    assertArrayEquals(withoutDebugInfo(classesDir.resolve(CLASS_RELATIVE)),
        withoutDebugInfo(committed), recompile);
  }

  /** The class rewritten without line numbers and variable names, which depend on javac flags. */
  private static byte[] withoutDebugInfo(Path classFile) throws Exception {
    ClassWriter writer = new ClassWriter(0);
    new ClassReader(Files.readAllBytes(classFile)).accept(writer, ClassReader.SKIP_DEBUG);
    return writer.toByteArray();
  }

  private static PreparedStatement recordingInsert(List<List<String>> inserts) throws Exception {
    String[] parameters = new String[6];
    PreparedStatement ps = mock(PreparedStatement.class);
    doAnswer(inv -> {
      parameters[(int) inv.getArgument(0) - 1] = inv.getArgument(1);
      return null;
    }).when(ps).setString(anyInt(), anyString());
    when(ps.executeUpdate()).thenAnswer(inv -> {
      inserts.add(Arrays.asList(parameters));
      return 1;
    });
    return ps;
  }

  /** A database where no insert adds a row, because of the key or (when absent) because of the id. */
  private static ConnectionProvider providerWithoutInserts(boolean keyPresent) throws Exception {
    PreparedStatement insert = mock(PreparedStatement.class);
    PreparedStatement keyLookup = mock(PreparedStatement.class);
    ResultSet found = mock(ResultSet.class);
    when(insert.executeUpdate()).thenReturn(0);
    when(keyLookup.executeQuery()).thenReturn(found);
    when(found.next()).thenReturn(keyPresent);
    ConnectionProvider cp = mock(ConnectionProvider.class);
    when(cp.getPreparedStatement(constant("INSERT_IF_MISSING_SQL"))).thenReturn(insert);
    when(cp.getPreparedStatement(constant("KEY_EXISTS_SQL"))).thenReturn(keyLookup);
    return cp;
  }

  private static ConnectionProvider failingProvider(SQLException failure) throws Exception {
    PreparedStatement statement = mock(PreparedStatement.class);
    when(statement.executeUpdate()).thenThrow(failure);
    ConnectionProvider cp = mock(ConnectionProvider.class);
    when(cp.getPreparedStatement(anyString())).thenReturn(statement);
    return cp;
  }

  private static String constant(String name) throws Exception {
    Field field = scriptClass.getDeclaredField(name);
    field.setAccessible(true);
    return (String) field.get(null);
  }

  private static int ensureCauses(ConnectionProvider cp) throws Exception {
    Object script = scriptClass.getDeclaredConstructor().newInstance();
    Method method = scriptClass.getDeclaredMethod("ensureCauses", ConnectionProvider.class);
    method.setAccessible(true);
    try {
      return (int) method.invoke(script, cp);
    } catch (InvocationTargetException e) {
      throw (Exception) e.getCause();
    }
  }

  /** Collects what the script logs as an error, through the logger module scripts inherit. */
  private static final class ErrorCapture extends AbstractAppender implements AutoCloseable {
    private final Logger logger;
    private final List<String> messages = new ArrayList<>();

    ErrorCapture() {
      super("capture-module-script-errors", null, null, true, Property.EMPTY_ARRAY);
      logger = (Logger) LogManager.getLogger(ExecutionLimitBaseProcess.class);
      start();
      logger.addAppender(this);
    }

    @Override
    public void append(LogEvent event) {
      if (Level.ERROR.equals(event.getLevel())) {
        messages.add(event.getMessage().getFormattedMessage());
      }
    }

    @Override
    public void close() {
      logger.removeAppender(this);
      stop();
    }
  }
}
