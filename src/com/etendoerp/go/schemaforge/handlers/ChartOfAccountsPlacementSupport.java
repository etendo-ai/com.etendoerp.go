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

package com.etendoerp.go.schemaforge.handlers;

import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.criterion.Restrictions;
import org.openbravo.base.exception.OBException;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.utility.Tree;
import org.openbravo.model.ad.utility.TreeNode;
import org.openbravo.model.financialmgmt.accounting.coa.ElementValue;

import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoErrorResponses;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.TenantOwnership;

/**
 * The "I — placement under the chosen parent" behaviour of {@link ChartOfAccountsHandler}
 * (ETP-6986), in its own class for the same Sonar {@code java:S1448} reason as
 * {@link ChartOfAccountsSaveValidationSupport}.
 *
 * <p>Core's {@code ElementValueEventHandler} never receives the parent: it places an account next to
 * the active account with the nearest lower code, on create and again when the code changes. Two
 * headings that share their 4 digits (4300A / 4300B) make that guess wrong. The pre-hook records the
 * parent the account must end up under in {@link #ATTR_PARENT_ID}; the post-hook moves the node there
 * once core has placed it.
 */
class ChartOfAccountsPlacementSupport {

  private static final Logger log = LogManager.getLogger(ChartOfAccountsPlacementSupport.class);

  /** Create-body key with the id of the heading the new subaccount goes under. */
  static final String FIELD_PARENT_ACCOUNT_ID = "parentAccountId";

  /** Mapped in the app's {@code backendErrors.js}, like {@link #ERR_NOT_PLACED}: keep both in step. */
  static final String ERR_INVALID_PARENT =
      "The selected parent account is not valid for this code.";

  /** {@code %s} is the account code. */
  static final String ERR_NOT_PLACED =
      "Account %s was saved, but not under the selected parent account.";

  /** {@link NeoContext} attribute with the id of the parent the saved account must end up under. */
  static final String ATTR_PARENT_ID =
      ChartOfAccountsPlacementSupport.class.getName() + ".parentId";

  private static final String LEVEL_BREAKDOWN = "D";
  private static final long SEQ_STEP = 10L;

  private static final String HQL_HOLDS_SUBACCOUNTS =
      "select ev.id from ADTreeNode n, FinancialMgmtElementValue ev "
      + "where ev.id = n.node and n.tree = :tree and n.reportSet = :parentId "
      + "and ev.summaryLevel = false";

  private static final String HQL_SIBLINGS =
      "select n, ev.searchKey from ADTreeNode n, FinancialMgmtElementValue ev "
      + "where ev.id = n.node and n.tree = :tree and n.reportSet = :parentId "
      + "and n.node <> :accountId";

  /**
   * Takes {@link #FIELD_PARENT_ACCOUNT_ID} out of a create body and checks it.
   *
   * @return {@code null} to go on with the create, or a 400 when that parent cannot hold the account
   */
  NeoResponse prepareCreate(NeoContext context) {
    JSONObject body = context.getRequestBody();
    if (body == null || !body.has(FIELD_PARENT_ACCOUNT_ID)) {
      return null;
    }
    String parentId = body.isNull(FIELD_PARENT_ACCOUNT_ID)
        ? null
        : body.optString(FIELD_PARENT_ACCOUNT_ID);
    body.remove(FIELD_PARENT_ACCOUNT_ID);
    if (StringUtils.isBlank(parentId)) {
      return null;
    }
    OBContext.setAdminMode(false);
    try {
      ElementValue parent = TenantOwnership.loadOwned(ElementValue.class, parentId);
      if (parent == null || !matchesPrefix(parent, body.optString(ChartOfAccountsHandler.FIELD_SEARCH_KEY))
          || !holdsSubaccounts(parent)) {
        return NeoResponse.error(400, ERR_INVALID_PARENT);
      }
      context.setAttribute(ATTR_PARENT_ID, parentId);
      return null;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /** Records the current parent when an update changes the code, which makes core guess it again. */
  void prepareCodeChange(NeoContext context) {
    JSONObject body = context.getRequestBody();
    String code = body == null ? null
        : body.optString(ChartOfAccountsHandler.FIELD_SEARCH_KEY, null);
    if (code == null || context.getRecordId() == null) {
      return;
    }
    OBContext.setAdminMode(false);
    try {
      ElementValue account = TenantOwnership.loadOwned(ElementValue.class, context.getRecordId());
      if (account == null || code.equals(account.getSearchKey())) {
        return;
      }
      TreeNode node = findNode(treeOf(account), account.getId());
      if (node != null) {
        context.setAttribute(ATTR_PARENT_ID, node.getReportSet());
      }
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * Moves the saved account under the recorded parent, keeping its siblings in code order. Goes
   * through DAL, as core does: in a batch, core places the next account from the same session.
   *
   * <p>The admin frame must keep the organization check off: the standard chart's nodes are in
   * organization 0, which the role of an invited user (level {@code "  O"}) cannot write.
   *
   * @return {@code null} when the account is under that parent, or a 500 that says it is not
   */
  NeoResponse apply(NeoContext context, String accountId) {
    String code = accountId;
    OBContext.setAdminMode(false);
    try {
      ElementValue account = accountId == null ? null
          : OBDal.getInstance().get(ElementValue.class, accountId);
      if (account == null) {
        throw new OBException("Saved account not found: " + accountId);
      }
      OBDal.getInstance().flush();
      // An update may leave the previous code in the session (see ensureGlItemForSubaccount's caller).
      OBDal.getInstance().getSession().refresh(account);
      code = account.getSearchKey();
      place(account, (String) context.getAttribute(ATTR_PARENT_ID));
      return null;
    } catch (Exception e) {
      log.error("Could not place account {} under its parent: {}", accountId, e.getMessage(), e);
      NeoErrorResponses.rollbackUnlessBatchOwned();
      return NeoResponse.error(500, String.format(ERR_NOT_PLACED, code));
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private void place(ElementValue account, String parentId) {
    Tree tree = treeOf(account);
    TreeNode node = findNode(tree, account.getId());
    if (node == null) {
      throw new OBException("No tree node for account " + account.getId());
    }
    if (parentId.equals(node.getReportSet())) {
      return;
    }
    ElementValue parent = OBDal.getInstance().get(ElementValue.class, parentId);
    // A root node has no parent account.
    if (parent != null && !tree.getId().equals(treeOf(parent).getId())) {
      throw new OBException("Parent " + parentId + " is in another accounts tree");
    }
    List<Object[]> siblings = OBDal.getInstance().getSession()
        .createQuery(HQL_SIBLINGS, Object[].class)
        .setParameter("tree", tree)
        .setParameter("parentId", parentId)
        .setParameter("accountId", account.getId())
        .list();
    long seqNo = SEQ_STEP;
    for (Object[] sibling : siblings) {
      if (((String) sibling[1]).compareTo(account.getSearchKey()) < 0) {
        seqNo = Math.max(seqNo, seqNoOf(sibling) + SEQ_STEP);
      }
    }
    for (Object[] sibling : siblings) {
      if (seqNoOf(sibling) >= seqNo) {
        ((TreeNode) sibling[0]).setSequenceNumber(seqNoOf(sibling) + SEQ_STEP);
      }
    }
    node.setReportSet(parentId);
    node.setSequenceNumber(seqNo);
    OBDal.getInstance().flush();
  }

  private static long seqNoOf(Object[] sibling) {
    Long seqNo = ((TreeNode) sibling[0]).getSequenceNumber();
    return seqNo == null ? 0L : seqNo;
  }

  /** A heading whose code starts with 4 digits only holds codes that start with the same 4. */
  private static boolean matchesPrefix(ElementValue parent, String code) {
    int length = ChartOfAccountsHandler.PGC_PREFIX_LENGTH;
    String prefix = StringUtils.left(parent.getSearchKey(), length);
    return !StringUtils.isNumeric(prefix) || prefix.length() < length || code.startsWith(prefix);
  }

  /** The last grouping level, or a heading above it that already holds subaccounts (P.G.4). */
  private static boolean holdsSubaccounts(ElementValue parent) {
    return LEVEL_BREAKDOWN.equals(parent.getElementLevel())
        || !OBDal.getInstance().getSession().createQuery(HQL_HOLDS_SUBACCOUNTS, String.class)
            .setParameter("tree", treeOf(parent))
            .setParameter("parentId", parent.getId())
            .setMaxResults(1)
            .list()
            .isEmpty();
  }

  /** The tree of the account's own chart: a client may own another, unused EV tree. */
  private static Tree treeOf(ElementValue account) {
    return account.getAccountingElement().getTree();
  }

  private static TreeNode findNode(Tree tree, String accountId) {
    OBCriteria<TreeNode> criteria = OBDal.getInstance().createCriteria(TreeNode.class);
    criteria.setFilterOnReadableClients(false);
    criteria.setFilterOnReadableOrganization(false);
    criteria.add(Restrictions.eq(TreeNode.PROPERTY_TREE, tree));
    criteria.add(Restrictions.eq(TreeNode.PROPERTY_NODE, accountId));
    criteria.setMaxResults(1);
    return (TreeNode) criteria.uniqueResult();
  }
}
