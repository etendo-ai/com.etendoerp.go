package com.etendoerp.go.modulescript;

import java.sql.PreparedStatement;
import java.util.List;

import org.openbravo.database.ConnectionProvider;
import org.openbravo.modulescript.ModuleScript;

import com.etendoerp.go.modulescript.EnsureSupportAccessSeedScript.TrlTable;
import com.etendoerp.go.modulescript.EnsureSupportAccessSeedScript.Translation;

/**
 * ETP-6515 — the Spanish texts of the extended access tab of the <i>Etendo GO Accounts</i> window
 * (table {@code ETGO_ENV_ACCESS_GRANT}) and of the messages its save refuses with.
 *
 * <p>The module's base language is en_US and it ships no translation module, so
 * {@code export.database} never exports its {@code _TRL} rows: they are written here, on every
 * {@code update.database}, as {@link EnsureDocumentStatusTranslationsScript} does. Each language is
 * written only when it is a system language, and a translation edited by a user is never
 * overwritten.
 */
public class EnsureAccessGrantTranslationsScript extends ModuleScript {

  /** The Spanish variants that get the texts, when they are system languages. */
  static final List<String> SPANISH_LANGUAGES = List.of("es_ES", "es_AR");

  static final Translation[] SPANISH_TEXTS = {
      new Translation(TrlTable.TAB, "F89CE14885F448E28136452ECE710083", "Acceso extendido"),
      new Translation(TrlTable.FIELD, "A3D651FC4C994C3F91B8CB19D1D79AA5", "Cuenta"),
      new Translation(TrlTable.FIELD, "288B2AEAB1AD4D7AA522F499575678E7", "Entorno"),
      new Translation(TrlTable.FIELD, "2419BFF3B5B44B8EB698CDF104B9EA1E", "Acceso hasta"),
      new Translation(TrlTable.FIELD, "37143E81B5114DB9B53A6B1A424EC790", "Compra"),
      // ETGO_AccessGrantDomainNotAllowed
      new Translation(TrlTable.MESSAGE, "703CB53A7D024B09B811A9163A5C4B3E",
          "El acceso extendido es solo para cuentas de los dominios de email internos."),
      // ETGO_AccessGrantEmailNotVerified
      new Translation(TrlTable.MESSAGE, "23A670E3BCD4488BA33C4EA5884AD3A8",
          "La cuenta no verificó su email, así que no se le puede extender el acceso."),
      // ETGO_AccessGrantNotOwnedProductive
      new Translation(TrlTable.MESSAGE, "66F37CF1D823454CA82212025CF616CD",
          "El entorno no es un entorno productivo activo del que esta cuenta sea dueña."),
      // ETGO_AccessGrantPastDate
      new Translation(TrlTable.MESSAGE, "6663EFF209BD4F82A6CBDD1F6854B7D5",
          "El acceso extendido no puede terminar antes de hoy."),
      // ETGO_AccessGrantDuplicate
      new Translation(TrlTable.MESSAGE, "E73686D21EE74E05A1DBC91205FD7699",
          "Este entorno ya tiene el acceso extendido: cambia su fecha."),
      // ETGO_AccessGrantDuplicatePass
      new Translation(TrlTable.MESSAGE, "AC1DF7E7FFF548CFADF04DE13311E10D",
          "Esta cuenta ya tiene un pase pendiente para una compra sin tarjeta."),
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
