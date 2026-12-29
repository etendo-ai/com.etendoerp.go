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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.openbravo.dal.service.OBDal;
import org.openbravo.database.ConnectionProvider;
import org.openbravo.service.db.DalConnectionProvider;
import org.openbravo.test.base.OBBaseTest;

/**
 * Real-database behaviour of {@code EnsureSiiExemptionCausesScript}: it creates only the System
 * causes whose key is missing, and never changes a row that exists.
 *
 * <p>The script runs against an empty temporary copy of {@code AEATSII_CAUSE_EXEMPTION}, which hides
 * the real table on this connection only and goes away with the rollback. The real rows cannot be
 * the fixture: invoices and taxes may reference them. The class that runs is the committed one, as
 * in {@code update.database}; {@link EnsureSiiExemptionCausesScriptTest} checks that it matches the
 * source.</p>
 *
 * @covers com.etendoerp.go.modulescript.EnsureSiiExemptionCausesScript
 */
public class EnsureSiiExemptionCausesScriptIntegrationTest extends OBBaseTest {

  private static final String SYSTEM = "0";
  private static final String E1_FIXED_ID = "F67899BE2D5A41FAA1395B6F0BDA45DB";
  private static final String E1_NAME = "Exenta por el artículo 20 de la Ley del IVA";
  private static final List<String> KEYS = List.of("E1", "E2", "E3", "E4", "E5", "E6");

  private static final String ALL_ROWS_WHERE = "SELECT CAST(c AS text) FROM "
      + "aeatsii_cause_exemption c WHERE ";
  private static final String ORDER = " ORDER BY aeatsii_cause_exemption_id";

  private static URLClassLoader loader;
  private static Class<?> scriptClass;

  @BeforeClass
  public static void loadCommittedScript() throws Exception {
    Path script = Paths.get("com", "etendoerp", "go", "modulescript",
        "EnsureSiiExemptionCausesScript.class");
    Path here = Paths.get("");
    Path classes = null;
    for (Path root : List.of(here, here.resolve(Paths.get("modules", "com.etendoerp.go")))) {
      Path candidate = root.resolve(Paths.get("build", "classes"));
      if (Files.isRegularFile(candidate.resolve(script))) {
        classes = candidate;
      }
    }
    assertTrue("the committed script class was not found from " + here.toAbsolutePath(),
        classes != null);
    loader = new URLClassLoader(new URL[] { classes.toUri().toURL() },
        EnsureSiiExemptionCausesScriptIntegrationTest.class.getClassLoader());
    scriptClass = Class.forName("com.etendoerp.go.modulescript.EnsureSiiExemptionCausesScript",
        true, loader);
  }

  @AfterClass
  public static void closeLoader() throws Exception {
    if (loader != null) {
      loader.close();
    }
  }

  @Before
  public void hideTheRealTable() throws Exception {
    setTestUserContext();
    execute("CREATE TEMPORARY TABLE aeatsii_cause_exemption "
        + "(LIKE aeatsii_cause_exemption INCLUDING ALL) ON COMMIT DROP");
    assertEquals("the script must only see the temporary copy", List.of("t"),
        rows("SELECT relpersistence FROM pg_class WHERE oid = "
            + "to_regclass('aeatsii_cause_exemption')"));
  }

  @After
  public void rollbackChanges() {
    OBDal.getInstance().rollbackAndClose();
  }

  @Test
  public void createsTheSixActiveNonDefaultSystemCausesAndASecondRunAddsNothing()
      throws Exception {
    assertEquals(6, ensureCauses());

    assertEquals(List.of(
        "E1|" + E1_NAME + "|IVA|N|Y|0|0",
        "E2|Exenta por el artículo 21 de la Ley del IVA|IVA|N|Y|0|0",
        "E3|Exenta por el artículo 22 de la Ley del IVA|IVA|N|Y|0|0",
        "E4|Exenta por los artículos 23 y 24 de la Ley del IVA|IVA|N|Y|0|0",
        "E5|Exenta por el artículo 25 de la Ley del IVA|IVA|N|Y|0|0",
        "E6|Exenta por otra causa|IVA|N|Y|0|0"),
        rows("SELECT concat_ws('|', key, name, taxtype, isdefault, isactive, ad_client_id, "
            + "ad_org_id) FROM aeatsii_cause_exemption ORDER BY key"));

    List<String> afterFirstRun = allRows();
    assertEquals(0, ensureCauses());
    assertEquals(afterFirstRun, allRows());
  }

  @Test
  public void systemCausesWithOtherIdsAreNotDuplicatedAndOnlyTheMissingOneIsCreated()
      throws Exception {
    for (String key : KEYS) {
      if (!"E3".equals(key)) {
        cause("R40-" + key, SYSTEM, key, "Y", "Cause " + key);
      }
    }
    List<String> existing = allRows();

    assertEquals(1, ensureCauses());

    assertEquals(KEYS, systemKeys());
    assertEquals(existing, rows(ALL_ROWS_WHERE + "key <> 'E3'" + ORDER));
  }

  @Test
  public void anInactiveOrRenamedSystemCauseStaysAsItIs() throws Exception {
    cause("INACTIVE", SYSTEM, "E1", "N", E1_NAME);
    cause("RENAMED", SYSTEM, "E2", "Y", "Renamed by an operator");
    List<String> existing = allRows();

    assertEquals(4, ensureCauses());

    assertEquals(KEYS, systemKeys());
    assertEquals(existing, rows(ALL_ROWS_WHERE + "key IN ('E1', 'E2')" + ORDER));
  }

  @Test
  public void clientCausesDoNotCountAsSystemOnesAndAreNotChanged() throws Exception {
    for (String key : KEYS) {
      cause("CLIENT-" + key, TEST_CLIENT_ID, key, "Y", "Client cause " + key);
    }
    List<String> clientRows = allRows();

    assertEquals(6, ensureCauses());

    assertEquals(KEYS, systemKeys());
    assertEquals(clientRows, rows(ALL_ROWS_WHERE + "ad_client_id <> '0'" + ORDER));
  }

  @Test
  public void aFixedIdMovedToAClientBlocksOnlyItsOwnCause() throws Exception {
    cause(E1_FIXED_ID, TEST_CLIENT_ID, "E1", "Y", E1_NAME);
    assertOnlyE1IsNotCreated();
  }

  @Test
  public void aFixedIdWithAnotherKeyBlocksOnlyItsOwnCause() throws Exception {
    cause(E1_FIXED_ID, SYSTEM, "X1", "Y", E1_NAME);
    assertOnlyE1IsNotCreated();
  }

  // ---------------------------------------------------------------------

  private void assertOnlyE1IsNotCreated() throws Exception {
    List<String> existing = allRows();

    assertEquals(5, ensureCauses());

    assertEquals(0, rows("SELECT key FROM aeatsii_cause_exemption WHERE ad_client_id = '0' "
        + "AND key = 'E1'").size());
    assertEquals(existing, rows(ALL_ROWS_WHERE + "aeatsii_cause_exemption_id = '" + E1_FIXED_ID
        + "'" + ORDER));
  }

  private static int ensureCauses() throws Exception {
    Object script = scriptClass.getDeclaredConstructor().newInstance();
    Method method = scriptClass.getDeclaredMethod("ensureCauses", ConnectionProvider.class);
    method.setAccessible(true);
    return (int) method.invoke(script, new DalConnectionProvider(false));
  }

  /** Inserts a cause dated in the past, so that any later write to it would show. */
  private static void cause(String id, String clientId, String key, String active, String name)
      throws Exception {
    try (PreparedStatement ps = OBDal.getInstance().getConnection().prepareStatement(
        "INSERT INTO aeatsii_cause_exemption (aeatsii_cause_exemption_id, ad_client_id, ad_org_id, "
            + "isactive, created, createdby, updated, updatedby, key, name, isdefault, taxtype) "
            + "VALUES (?, ?, '0', ?, DATE '2020-01-01', '0', DATE '2020-01-01', '0', ?, ?, 'N', "
            + "'IVA')")) {
      ps.setString(1, id);
      ps.setString(2, clientId);
      ps.setString(3, active);
      ps.setString(4, key);
      ps.setString(5, name);
      assertEquals(1, ps.executeUpdate());
    }
  }

  private static List<String> systemKeys() throws Exception {
    return rows("SELECT key FROM aeatsii_cause_exemption WHERE ad_client_id = '0' ORDER BY key");
  }

  private static List<String> allRows() throws Exception {
    return rows(ALL_ROWS_WHERE + "true" + ORDER);
  }

  private static void execute(String sql) throws Exception {
    try (PreparedStatement ps = OBDal.getInstance().getConnection().prepareStatement(sql)) {
      ps.execute();
    }
  }

  private static List<String> rows(String sql) throws Exception {
    List<String> values = new ArrayList<>();
    try (PreparedStatement ps = OBDal.getInstance().getConnection().prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        values.add(rs.getString(1));
      }
    }
    return values;
  }
}
