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

package com.etendoerp.go.schemaforge.util;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.hibernate.criterion.Restrictions;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.erpCommon.utility.DimensionDisplayUtility;
import org.openbravo.erpCommon.utility.OBLedgerUtils;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.financialmgmt.accounting.coa.AcctSchemaElement;

/**
 * Which accounting dimensions are active for the caller's client and organization — the one answer
 * behind the {@code @ACCT_DIMENSION_DISPLAY@} display logic (ETP-4529) and behind the server-side
 * gate of ETP-6413, so the UI and the MCP/REST write path cannot disagree.
 *
 * <p><b>Two client types, as the UI treats them.</b></p>
 * <ul>
 *   <li><b>Centrally maintained</b> ({@code Client.isAcctdimCentrallyMaintained}): the answer is the
 *       client's per-document-type, per-level configuration
 *       ({@link DimensionDisplayUtility#getAccountingDimensionConfiguration}), read at the key
 *       {@code $Element_<dim>_<docBaseType>_<level>}.</li>
 *   <li><b>Not centrally maintained</b>: the dimension is active when the organization's ledger
 *       carries an active {@code C_AcctSchema_Element} of that type (key {@code $Element_<dim>}).</li>
 * </ul>
 *
 * <p>Generic by construction: it takes element types ({@code PJ}, {@code CC}, ...), a table id and
 * document base types as arguments and names no entity. The decision itself
 * ({@link #isActive(Map, String, Collection, String)}) is a pure function over the flag map, so it is
 * testable without a database.</p>
 */
public final class AccountingDimensionActivation {

  /** Key prefix of the per-dimension flags, shared with Core's display logic. */
  private static final String ELEMENT_PREFIX = "$Element_";
  private static final String YES = "Y";
  private static final String NO = "N";

  /** Element types the display logic context carries a flag for. */
  private static final String[] ELEMENT_TYPES =
      { "MC", "AY", "OT", "AS", "CC", "U1", "U2", "PJ", "BU", "PR", "BP", "OO" };

  private AccountingDimensionActivation() {
  }

  /**
   * Resolves the flag map of the given client, exactly as the display logic context needs it: the
   * {@code $IsAcctDimCentrally} flag plus every {@code $Element_...} entry. Extracted from
   * {@code NeoDisplayLogicHelper.buildEvalContext} (Sonar S3776: the centrally- vs
   * non-centrally-maintained branching pushed cognitive complexity past the threshold) so the
   * display logic and the write gate read the same thing.
   *
   * <p>ETP-4529: for a client that is not centrally maintained, classic Etendo resolves
   * {@code $Element_<type>} from the HTTP session populated once at login by
   * {@code LoginUtils#doLogin}. NEO is stateless (JWT), so there is no session: the same query is
   * replayed live, per request, scoped to the caller's own ledger.</p>
   *
   * @param client the client to resolve for
   * @param obCtx  the caller's context, whose current organization selects the ledger
   * @return the flags, never {@code null}
   */
  public static Map<String, Object> resolveFlags(Client client, OBContext obCtx) {
    Map<String, Object> flags = new HashMap<>();
    boolean isCentrally = client.isAcctdimCentrallyMaintained();
    flags.put(DimensionDisplayUtility.IsAcctDimCentrally, isCentrally ? YES : NO);
    if (isCentrally) {
      flags.putAll(DimensionDisplayUtility.getAccountingDimensionConfiguration(client));
      return flags;
    }
    String acctSchemaId = OBLedgerUtils.getOrgLedger(obCtx.getCurrentOrganization().getId());
    Set<String> activeElementTypes = acctSchemaId != null
        ? queryActiveElementTypes(acctSchemaId)
        : Collections.emptySet();
    for (String el : ELEMENT_TYPES) {
      flags.put(ELEMENT_PREFIX + el, activeElementTypes.contains(el) ? YES : NO);
    }
    return flags;
  }

  /**
   * The flags for the caller's own client and organization, read in admin mode so the answer does
   * not depend on the caller's read access to the accounting schema (a role that cannot read it
   * would otherwise see every dimension as off and be refused on a legitimate write).
   *
   * @return the flags, never {@code null}
   */
  public static Map<String, Object> currentFlags() {
    OBContext obCtx = OBContext.getOBContext();
    NeoAdminMode.enter();
    try {
      Client client = OBDal.getInstance().get(Client.class, obCtx.getCurrentClient().getId());
      return resolveFlags(client, obCtx);
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * The decision, pure. Mirrors the display logic Core compiles for a dimension field:
   * {@code (isCentrally='N' && $Element_X='Y') || (isCentrally='Y' && $Element_X_<doc>_<level>='Y')}.
   *
   * <p>A centrally maintained client is judged per document base type; with several candidates
   * (the document type is not known yet) the dimension is active when it is displayed for any of
   * them. When the answer cannot be computed — no candidate document type, or no level for the
   * table — it is <b>active</b>: refusing a write on an unknown is worse than letting it through,
   * which is the direction every fence of this module fails.</p>
   *
   * @param flags         the map from {@link #resolveFlags}
   * @param elementType   the dimension code, e.g. {@code PJ}
   * @param docBaseTypes  candidate document base types, e.g. {@code SOO}; only read when the client
   *                      is centrally maintained
   * @param level         the table's level ({@code H}, {@code L}); only read when centrally maintained
   * @return whether the dimension is active
   */
  public static boolean isActive(Map<String, ?> flags, String elementType,
      Collection<String> docBaseTypes, String level) {
    if (!YES.equals(flags.get(DimensionDisplayUtility.IsAcctDimCentrally))) {
      return YES.equals(flags.get(ELEMENT_PREFIX + elementType));
    }
    if (docBaseTypes == null || docBaseTypes.isEmpty() || level == null) {
      return true;
    }
    for (String docBaseType : docBaseTypes) {
      if (YES.equals(flags.get(ELEMENT_PREFIX + elementType + "_" + docBaseType + "_" + level))) {
        return true;
      }
    }
    return false;
  }

  /**
   * The element types, out of {@code elementTypes}, that are not active for the caller.
   *
   * @param elementTypes the dimension codes to judge
   * @param tableId      the AD table of the record being served or written; selects the level
   * @param docBaseTypes candidate document base types (see {@link #isActive})
   * @return the inactive ones, in the order given; empty when all are active
   */
  public static Set<String> inactiveElements(Collection<String> elementTypes, String tableId,
      Collection<String> docBaseTypes) {
    Map<String, Object> flags = currentFlags();
    Set<String> inactive = new java.util.LinkedHashSet<>();
    for (String elementType : elementTypes) {
      if (!isActive(flags, elementType, docBaseTypes, levelOf(tableId, elementType))) {
        inactive.add(elementType);
      }
    }
    return inactive;
  }

  /**
   * The level ({@code H}, {@code L}, ...) Core maps the table to for the dimension — the lookup
   * {@code DimensionDisplayUtility#computeAccountingDimensionDisplayLogic} performs when it
   * compiles the display logic.
   *
   * @return the level, or {@code null} when the table has no mapping
   */
  static String levelOf(String tableId, String elementType) {
    if (tableId == null) {
      return null;
    }
    NeoAdminMode.enter();
    try {
      // @formatter:off
      List<String> levels = OBDal.getInstance().getSession().createQuery(
          "select distinct dm.level"
          + "  from ADDimensionMapping as dm"
          + " where dm.table.id = :tableId"
          + "   and dm.accountingDimension = :dimension", String.class)
          .setParameter("tableId", tableId)
          .setParameter("dimension", elementType)
          .list();
      // @formatter:on
      return levels.isEmpty() ? null : levels.get(0);
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * Returns the {@code ElementType} of every active {@link AcctSchemaElement} row for the given
   * accounting schema — e.g. {@code "PJ"} (Project), {@code "CC"} (Cost Center) — mirroring the
   * query {@code LoginUtils#doLogin} runs once at classic-Etendo login time
   * ({@code Attribute_data.xsql#selectAcctSchema}), but live and scoped to the caller's own
   * tenant/ledger rather than cached in an HTTP session.
   */
  private static Set<String> queryActiveElementTypes(String acctSchemaId) {
    OBCriteria<AcctSchemaElement> criteria =
        OBDal.getInstance().createCriteria(AcctSchemaElement.class);
    criteria.add(Restrictions.eq(AcctSchemaElement.PROPERTY_ACCOUNTINGSCHEMA + ".id", acctSchemaId));
    criteria.add(Restrictions.eq(AcctSchemaElement.PROPERTY_ACTIVE, true));
    Set<String> types = new HashSet<>();
    for (AcctSchemaElement element : criteria.list()) {
      types.add(element.getType());
    }
    return types;
  }
}
