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

package com.etendoerp.go.schemaforge.util;

import org.openbravo.model.ad.datamodel.Column;
import org.openbravo.model.ad.ui.Tab;

/**
 * Whether a tab writes a sales or purchase document (ETP-6510).
 *
 * <p>{@code AD_Window.IsSOTrx} always has a value, so on a window that is neither side (a journal,
 * an asset, a user) it says nothing. The table does: only a document with a direction has its own
 * {@code IsSOTrx} column.
 */
public final class DocumentDirection {

  private static final String DIRECTION_COLUMN = "IsSOTrx";

  private DocumentDirection() {
  }

  /**
   * Tells whether the records of a tab carry their own sales or purchase direction.
   *
   * @param tab the tab written or queried, may be {@code null}
   * @return {@code true} when the tab's table has an active {@code IsSOTrx} column
   */
  public static boolean isDeclaredBy(Tab tab) {
    if (tab == null || tab.getTable() == null) {
      return false;
    }
    for (Column column : tab.getTable().getADColumnList()) {
      if (Boolean.TRUE.equals(column.isActive())
          && DIRECTION_COLUMN.equalsIgnoreCase(column.getDBColumnName())) {
        return true;
      }
    }
    return false;
  }
}
