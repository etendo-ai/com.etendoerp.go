package com.etendoerp.go.modulescript;

import java.sql.PreparedStatement;
import java.util.List;

import org.openbravo.database.ConnectionProvider;
import org.openbravo.modulescript.ModuleScript;

import com.etendoerp.go.modulescript.EnsureSupportAccessSeedScript.TrlTable;
import com.etendoerp.go.modulescript.EnsureSupportAccessSeedScript.Translation;

/**
 * ETP-6421 (QA CP-11) — the Spanish names of the Etendo GO windows whose {@code es_ES} row kept
 * the English name: Invoice Inbox and Match Rule (this module's) and Remittance
 * ({@code org.openbravo.module.remittance}, which ships no Spanish translation). The MCP's
 * {@code etendo_discover} names a window by its {@code AD_Window_Trl} row in the user's language,
 * so without these a Spanish user read "Invoice Inbox". The texts are the ones the SPA shows.
 *
 * <p>Window and menu entry both, so Classic names them the same way. {@code export.database} never
 * exports this module's {@code _TRL} rows: they are written here, on every {@code update.database},
 * as {@link EnsureDocumentStatusTranslationsScript} does. Each language is written only when it is
 * a system language, and a translation edited by a user is never overwritten.</p>
 */
public class EnsureWindowNameTranslationsScript extends ModuleScript {

  /** The Spanish variants that get the texts, when they are system languages. */
  static final List<String> SPANISH_LANGUAGES = List.of("es_ES", "es_AR");

  private static final String INVOICE_INBOX = "Bandeja de facturas";
  private static final String MATCH_RULE = "Reglas de matcheo";
  private static final String REMITTANCE = "Remesas";

  static final Translation[] SPANISH_TEXTS = {
      new Translation(TrlTable.WINDOW, "81AC659E93504927B459E0CAE80CE923", INVOICE_INBOX),
      new Translation(TrlTable.MENU, "581A06FAE09540B58D316136EC023B3A", INVOICE_INBOX),
      new Translation(TrlTable.WINDOW, "24963D64E83B4543A7F6BD248CF944EE", MATCH_RULE),
      new Translation(TrlTable.MENU, "4D95B441E562435F9409AEC0FD7980C0", MATCH_RULE),
      new Translation(TrlTable.WINDOW, "FF8080812E71F7C7012E71FD0499001B", REMITTANCE),
      new Translation(TrlTable.MENU, "FF8080812E71F7C7012E72050E0A0048", REMITTANCE),
  };

  @Override
  public void execute() {
    try {
      ConnectionProvider cp = getConnectionProvider();
      for (String language : SPANISH_LANGUAGES) {
        for (Translation translation : SPANISH_TEXTS) {
          write(cp, translation, language);
        }
      }
    } catch (Exception e) {
      handleError(e);
    }
  }

  private static void write(ConnectionProvider cp, Translation translation, String language)
      throws Exception {
    try (PreparedStatement ps = cp.getPreparedStatement(translation.table.insertSql)) {
      ps.setString(1, translation.text);
      ps.setString(2, language);
      ps.setString(3, translation.id);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = cp.getPreparedStatement(translation.table.updateSql)) {
      ps.setString(1, translation.text);
      ps.setString(2, translation.id);
      ps.setString(3, language);
      ps.setString(4, translation.text);
      ps.executeUpdate();
    }
  }
}
