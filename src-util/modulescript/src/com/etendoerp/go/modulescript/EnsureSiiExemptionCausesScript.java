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

import java.sql.PreparedStatement;
import java.sql.ResultSet;

import org.openbravo.database.ConnectionProvider;
import org.openbravo.modulescript.ModuleScript;

/**
 * ETP-6720 — makes sure the six shared SII exemption causes (E1-E6, {@code ad_client_id = '0'})
 * exist in {@code AEATSII_CAUSE_EXEMPTION}, creating the missing ones and leaving every existing
 * row alone. They feed the "Causa de exención" selector of the invoice SIF tab for every client;
 * without them that selector is empty on a new installation.
 *
 * <p><b>Why a module script and not sourcedata.</b> The table belongs to
 * {@code org.openbravo.module.sii} and is not in the {@code AD} dataset, so
 * {@code update.database} never loaded the XML this module used to ship for it. Adding it to that
 * dataset is not an option: it also holds client rows, which DBSM would then treat as module-owned
 * (see {@link EnsureLegacyPlanScript}).</p>
 *
 * <p><b>What counts as present.</b> A System row with the same key, whatever its id, name or active
 * flag. Ids differ between environments (data-fix {@code R40-aeatsii-cause-exemption-catalog}
 * generated them), and a cause an operator deactivated must stay deactivated. Client rows never
 * count and are never touched.</p>
 *
 * <p><b>Names.</b> Keep key, name and tax type equal to the lists in the schema_forge data-fixes
 * R40 and {@code R61-sii-cause-exemption-dedupe}: R61 matches client copies to these rows by those
 * three values.</p>
 *
 * <p><b>When it runs.</b> On every {@code update.database} (no execution limits), after DBSM has
 * applied the model, and on {@code install.source} through {@code import.sample.data}. A failed
 * statement fails {@code update.database} through {@link #handleError}; {@code import.sample.data}
 * only prints the stack trace and goes on. There is no check for a missing table: the SII module is
 * a declared dependency, and this module's own metadata already references its columns.</p>
 *
 * <p><b>Self-contained on purpose</b>, and <b>the compiled class is committed</b>, for the reasons
 * given in {@link EnsureLegacyPlanScript}. After ANY edit to this source, re-run
 * {@code ./gradlew compile.modulescript -Dmodule=com.etendoerp.go} and {@code git add -f
 * build/classes/com/etendoerp/go/modulescript/EnsureSiiExemptionCausesScript.class}.</p>
 */
public class EnsureSiiExemptionCausesScript extends ModuleScript {

  static final String TAX_TYPE = "IVA";

  /** Id used when the row is created, key and name of each cause. */
  static final String[][] CAUSES = {
      { "F67899BE2D5A41FAA1395B6F0BDA45DB", "E1", "Exenta por el artículo 20 de la Ley del IVA" },
      { "38EEB902E38842A49DA1B7CD10E55E16", "E2", "Exenta por el artículo 21 de la Ley del IVA" },
      { "497304DE9B6E4CC6B44B2DA1A0E27207", "E3", "Exenta por el artículo 22 de la Ley del IVA" },
      { "103EA3AD0A424D7D9A1FB06960FB3BAB", "E4",
          "Exenta por los artículos 23 y 24 de la Ley del IVA" },
      { "AFF6CD640B954C8AA4DB67C0F46D62D8", "E5", "Exenta por el artículo 25 de la Ley del IVA" },
      { "AE02FDDAFBA745AEB94167E13EEE5521", "E6", "Exenta por otra causa" } };

  /**
   * Inserts one cause unless a System row has its key. The id is also checked, against the whole
   * table, so the primary key can never reject the insert. No cause is a default: the right one
   * depends on the operation and the user must choose it.
   */
  static final String INSERT_IF_MISSING_SQL = "INSERT INTO AEATSII_Cause_Exemption "
      + "(AEATSII_Cause_Exemption_ID, AD_Client_ID, AD_Org_ID, IsActive, Created, CreatedBy, "
      + "Updated, UpdatedBy, Key, Name, IsDefault, TaxType) "
      + "SELECT ?, '0', '0', 'Y', now(), '0', now(), '0', ?, ?, 'N', ? "
      + "WHERE NOT EXISTS (SELECT 1 FROM AEATSII_Cause_Exemption "
      + "WHERE (AD_Client_ID = '0' AND Key = ?) OR AEATSII_Cause_Exemption_ID = ?)";

  static final String KEY_EXISTS_SQL = "SELECT 1 FROM AEATSII_Cause_Exemption "
      + "WHERE AD_Client_ID = '0' AND Key = ?";

  @Override
  public void execute() {
    try {
      ensureCauses(getConnectionProvider());
    } catch (Exception e) {
      handleError(e);
    }
  }

  /**
   * Inserts the causes that have no System row.
   *
   * @return the number of rows inserted: 6 on a database that had none, 0 when all are present
   */
  int ensureCauses(ConnectionProvider cp) throws Exception {
    int inserted = 0;
    for (String[] cause : CAUSES) {
      int created = insertIfMissing(cp, cause[0], cause[1], cause[2]);
      inserted += created;
      if (created == 0 && !keyExists(cp, cause[1])) {
        // Only reachable when the row with the fixed id was re-keyed or moved to a client by hand.
        log4j.error("AEATSII_Cause_Exemption " + cause[0] + " exists but is not the System row of "
            + "cause " + cause[1] + ", so the cause was not created and the invoice selector does "
            + "not offer it. Restore the key and client of that row.");
      }
    }
    if (inserted > 0) {
      log4j.info("Created " + inserted + " shared SII exemption cause(s)");
    }
    return inserted;
  }

  private int insertIfMissing(ConnectionProvider cp, String id, String key, String name)
      throws Exception {
    try (PreparedStatement ps = cp.getPreparedStatement(INSERT_IF_MISSING_SQL)) {
      ps.setString(1, id);
      ps.setString(2, key);
      ps.setString(3, name);
      ps.setString(4, TAX_TYPE);
      ps.setString(5, key);
      ps.setString(6, id);
      return ps.executeUpdate();
    }
  }

  private boolean keyExists(ConnectionProvider cp, String key) throws Exception {
    try (PreparedStatement ps = cp.getPreparedStatement(KEY_EXISTS_SQL)) {
      ps.setString(1, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
