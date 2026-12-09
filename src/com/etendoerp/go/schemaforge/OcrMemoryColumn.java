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

package com.etendoerp.go.schemaforge;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.dal.service.OBDal;

/** Resolves the optional internal text column configured for an OCR line entity. */
final class OcrMemoryColumn {
  private static final Pattern IDENTIFIER = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_]*");
  private static final String CONFIG_SQL = "SELECT c.columnname FROM etgo_sf_entity e"
      + " JOIN etgo_sf_spec s ON s.etgo_sf_spec_id = e.etgo_sf_spec_id"
      + " JOIN ad_tab tab ON tab.ad_tab_id = e.ad_tab_id"
      + " JOIN ad_table t ON t.ad_table_id = tab.ad_table_id"
      + " JOIN ad_column c ON c.ad_column_id = e.ocr_memory_column_id"
      + " AND c.ad_table_id = tab.ad_table_id"
      + " WHERE lower(s.name) = :spec AND lower(e.name) = :entity AND lower(t.tablename) = :table"
      + " AND s.isactive = 'Y' AND e.isactive = 'Y' AND e.isincluded = 'Y' AND c.isactive = 'Y'"
      + " AND c.ad_reference_id = '10' AND c.fieldlength > 0 AND c.ismandatory = 'N'"
      + " AND c.iskey = 'N' AND c.isupdateable = 'Y' AND c.isencrypted = 'N'"
      + " AND coalesce(c.isdesencryptable, 'N') = 'N' AND coalesce(c.istranslated, 'N') = 'N'"
      + " AND coalesce(c.istransient, 'N') = 'N' AND c.sqllogic IS NULL"
      + " AND c.computation_mode IS NULL"
      + " AND NOT EXISTS (SELECT 1 FROM ad_field f WHERE f.ad_column_id = c.ad_column_id"
      + " AND f.isactive = 'Y')"
      + " AND NOT EXISTS (SELECT 1 FROM etgo_sf_field f WHERE f.ad_column_id = c.ad_column_id"
      + " AND f.isactive = 'Y' AND f.isincluded = 'Y'"
      + " AND coalesce(f.visibility, '') <> 'discarded')";

  private OcrMemoryColumn() {
  }

  static Optional<Property> resolve(String specName, String entityName, String dalEntityName) {
    Entity entity = ModelProvider.getInstance().getEntity(dalEntityName);
    Object found = OBDal.getInstance().getSession().createNativeQuery(CONFIG_SQL)
        .setParameter("spec", specName.toLowerCase(Locale.ROOT))
        .setParameter("entity", entityName.toLowerCase(Locale.ROOT))
        .setParameter("table", entity.getTableName().toLowerCase(Locale.ROOT))
        .uniqueResult();
    if (!(found instanceof String) || !IDENTIFIER.matcher((String) found).matches()) {
      return Optional.empty();
    }
    Property property = entity.getPropertyByColumnName((String) found, false);
    return Optional.ofNullable(property).filter(p -> !p.isTransient() && p.isUpdatable()
        && String.class.equals(p.getPrimitiveType()) && p.getFieldLength() > 0);
  }
}
