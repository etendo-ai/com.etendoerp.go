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
package com.etendoerp.go.schemaforge.handlers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.util.List;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.criterion.Restrictions;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.ad.utility.Tree;
import org.openbravo.model.ad.utility.TreeNode;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.financialmgmt.accounting.coa.Element;
import org.openbravo.model.financialmgmt.accounting.coa.ElementValue;
import org.openbravo.test.base.OBBaseTest;

import com.etendoerp.go.schemaforge.BatchService;
import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoEndpointType;
import com.etendoerp.go.schemaforge.NeoResponse;

/**
 * Real-PostgreSQL proof of where a subaccount ends up in the accounts tree when the user chose its
 * parent, and of which tree the chart is read from.
 *
 * <p>Every test builds its own tree, account element and accounts in the sample client; node
 * positions are set explicitly. Nothing commits: {@link #rollbackChanges()} rolls it all back.
 *
 * @covers com.etendoerp.go.schemaforge.handlers.ChartOfAccountsPlacementSupport
 * @covers com.etendoerp.go.schemaforge.handlers.ChartOfAccountsHandler
 */
public class ChartOfAccountsPlacementIntegrationTest extends OBBaseTest {

  private static final String ROOT = "0";

  private final ChartOfAccountsPlacementSupport placement = new ChartOfAccountsPlacementSupport();
  private final ChartOfAccountsHandler handler = new ChartOfAccountsHandler();

  private Tree tree;
  private Element element;
  private ElementValue headingA;
  private ElementValue headingB;

  @Before
  public void buildChart() {
    setTestUserContext();
    tree = newTree();
    element = newElement(tree);
    headingA = account("4300A", true, "D", ROOT, 10);
    headingB = account("4300B", true, "D", ROOT, 20);
  }

  @After
  public void rollbackChanges() {
    while (OBContext.getOBContext() != null
        && OBContext.getOBContext().isInAdministratorMode()) {
      OBContext.restorePreviousMode();
    }
    OBDal.getInstance().rollbackAndClose();
  }

  // ── placement ─────────────────────────────────────────────────────────────

  @Test
  public void theNewAccountMovesUnderTheChosenParent() {
    ElementValue created = leaf("43006106", headingA, 20);

    assertNull(placement.apply(chosen(headingB), created.getId()));

    assertPosition(created, headingB, 10);
  }

  @Test
  public void siblingsStayInCodeOrder() {
    ElementValue lower = leaf("43000000", headingB, 10);
    ElementValue higher = leaf("43009000", headingB, 20);
    ElementValue created = leaf("43006108", headingA, 10);

    assertNull(placement.apply(chosen(headingB), created.getId()));

    assertPosition(lower, headingB, 10);
    assertPosition(created, headingB, 20);
    assertPosition(higher, headingB, 30);
  }

  @Test
  public void anAccountAlreadyUnderTheChosenParentIsNotTouched() {
    ElementValue sibling = leaf("43009000", headingB, 20);
    ElementValue created = leaf("43006108", headingB, 70);

    assertNull(placement.apply(chosen(headingB), created.getId()));

    assertPosition(created, headingB, 70);
    assertPosition(sibling, headingB, 20);
  }

  @Test
  public void aMissingTreeNodeIsReported() throws Exception {
    ElementValue created = leaf("43006199", headingA, 10);
    TreeNode placed = node(created);
    OBContext.setAdminMode(true);
    try {
      OBDal.getInstance().remove(placed);
      OBDal.getInstance().flush();
    } finally {
      OBContext.restorePreviousMode();
    }

    NeoResponse response = placement.apply(chosen(headingB), created.getId());

    assertNotPlaced(response, "43006199");
  }

  @Test
  public void aMissingAccountIdIsReported() {
    NeoResponse response = placement.apply(chosen(headingB), null);

    assertNotNull(response);
    assertEquals(500, response.getHttpStatus());
  }

  @Test
  public void changingTheCodeKeepsTheParent() throws Exception {
    leaf("43000000", headingB, 10);
    ElementValue account = leaf("43006108", headingA, 10);
    NeoContext ctx = context("PATCH", account.getId(),
        new JSONObject().put("searchKey", "43000108"));

    assertNull(handler.handle(ctx));
    // What the save and core's re-guess from the nearest lower code do next.
    account.setSearchKey("43000108");
    OBDal.getInstance().save(account);
    OBDal.getInstance().flush();
    place(account, headingB.getId(), 20);
    assertNull(handler.afterHandle(ctx));

    assertEquals(headingA.getId(), node(account).getReportSet());
  }

  @Test
  public void theChosenParentIsSetThroughTheCreateHooks() throws Exception {
    NeoContext ctx = context("POST", null, new JSONObject()
        .put("searchKey", "43006108").put("parentAccountId", headingB.getId()));

    assertNull(handler.handle(ctx));
    // The default create, with core's guess from the nearest lower code.
    ElementValue created = leaf("43006108", headingA, 20);
    ctx.setPreviousResult(NeoResponse.ok(new JSONObject().put("response", new JSONObject()
        .put("data", new JSONArray().put(new JSONObject().put("id", created.getId()))))));
    assertNull(handler.afterHandle(ctx));

    assertPosition(created, headingB, 10);
  }

  @Test
  public void aParentFromAnotherTreeIsReportedAndNothingMoves() throws Exception {
    ElementValue created = leaf("43006108", headingA, 20);
    Tree ownTree = tree;
    Element ownElement = element;
    tree = newTree();
    element = newElement(tree);
    ElementValue foreign = account("4300C", true, "D", ROOT, 10);
    tree = ownTree;
    element = ownElement;

    // Batch-owned, so the failure does not roll the fixture back before it can be read.
    batchTransaction("beginCallerOwnedTransaction");
    try {
      assertNotPlaced(placement.apply(chosen(foreign), created.getId()), "43006108");
    } finally {
      batchTransaction("endCallerOwnedTransaction");
    }

    assertPosition(created, headingA, 20);
  }

  // ── a user who cannot write organization * (every invited GO user) ────────

  @Test
  public void aLevelOUserShiftsASiblingWhoseNodeIsInStarOrganization() {
    ElementValue sibling = leaf("43001000", headingA, 10);
    moveNodeToStarOrganization(sibling);
    ElementValue created = leaf("43000107", headingB, 10);
    becomeLevelOUser();

    OBContext.setAdminMode(); // the frame NEO holds around the hooks
    try {
      assertNull(placement.apply(chosen(headingA), created.getId()));
    } finally {
      OBContext.restorePreviousMode();
    }

    assertPosition(created, headingA, 10);
    assertPosition(sibling, headingA, 20);
  }

  @Test
  public void aLevelOUserKeepsTheParentOfAStarOrganizationNodeOnCodeChange() throws Exception {
    ElementValue account = leaf("43006108", headingA, 10);
    moveNodeToStarOrganization(account);
    becomeLevelOUser();
    NeoContext ctx = context("PATCH", account.getId(),
        new JSONObject().put("searchKey", "43000108"));

    OBContext.setAdminMode();
    try {
      assertNull(handler.handle(ctx));
      // What the save and core's re-guess do next, without the organization check.
      account.setSearchKey("43000108");
      TreeNode reGuessed = node(account);
      reGuessed.setReportSet(headingB.getId());
      OBDal.getInstance().flush();

      assertNull(handler.afterHandle(ctx));
    } finally {
      OBContext.restorePreviousMode();
    }

    assertEquals(headingA.getId(), node(account).getReportSet());
  }

  // ── which headings can be chosen ──────────────────────────────────────────

  @Test
  public void aPostingAccountCannotBeTheParent() throws Exception {
    ElementValue posting = leaf("43001000", headingA, 10);

    assertRefused(posting, "43006108");
  }

  @Test
  public void aHeadingThatOnlyGroupsHeadingsCannotBeTheParent() throws Exception {
    ElementValue group = account("430A", true, "C", ROOT, 30);
    account("4304A", true, "D", group.getId(), 10);

    assertRefused(group, "43006108");
  }

  @Test
  public void aHeadingThatAlreadyHoldsSubaccountsIsAccepted() throws Exception {
    ElementValue heading = account("P.G.4", true, "C", ROOT, 30);
    leaf("99900000", heading, 10);

    assertAccepted(heading, "99900001");
  }

  @Test
  public void anEmptyBreakdownHeadingIsAccepted() throws Exception {
    assertAccepted(headingB, "43006108");
  }

  // ── which tree the chart reads ────────────────────────────────────────────

  @Test
  public void theTreeOfTheLedgerElementIsReadNotAnyAccountsTree() throws Exception {
    ElementValue created = leaf("43006108", headingA, 10);
    newTree(); // a stray accounts tree nothing points to
    OBDal.getInstance().flush();
    OBDal.getInstance().getSession()
        .createNativeQuery("UPDATE c_acctschema_element SET c_element_id = :elementId "
            + "WHERE ad_client_id = :clientId AND elementtype = 'AC'")
        .setParameter("elementId", element.getId())
        .setParameter("clientId", TEST_CLIENT_ID)
        .executeUpdate();
    NeoContext ctx = NeoContext.builder()
        .specName("chart-of-accounts").entityName("elementValue")
        .endpointType(NeoEndpointType.CRUD).httpMethod("GET")
        .obContext(OBContext.getOBContext())
        .previousResult(NeoResponse.ok(new JSONObject().put("response", new JSONObject()
            .put("data", new JSONArray().put(new JSONObject().put("id", created.getId()))))))
        .build();

    NeoResponse response = handler.afterHandle(ctx);

    JSONObject row = response.getBody().getJSONObject("response").getJSONArray("data")
        .getJSONObject(0);
    assertEquals(headingA.getId(), row.get("parentId"));
    assertEquals("4300A", row.getJSONArray("ancestors").getJSONObject(0).getString("value"));
  }

  // ── helpers ───────────────────────────────────────────────────────────────

  private static NeoContext context(String method, String recordId, JSONObject body) {
    return NeoContext.builder()
        .specName("chart-of-accounts").entityName("elementValue")
        .endpointType(NeoEndpointType.CRUD).httpMethod(method).recordId(recordId)
        .requestBody(body).obContext(OBContext.getOBContext()).build();
  }

  /** A context whose pre-hook already accepted {@code parent}. */
  private static NeoContext chosen(ElementValue parent) {
    NeoContext ctx = context("POST", null, new JSONObject());
    ctx.setAttribute(ChartOfAccountsPlacementSupport.ATTR_PARENT_ID, parent.getId());
    return ctx;
  }

  private void assertRefused(ElementValue parent, String code) throws Exception {
    NeoContext ctx = context("POST", null,
        new JSONObject().put("searchKey", code).put("parentAccountId", parent.getId()));

    NeoResponse response = placement.prepareCreate(ctx);

    assertNotNull("the parent must be refused", response);
    assertEquals(400, response.getHttpStatus());
    assertNull(ctx.getAttribute(ChartOfAccountsPlacementSupport.ATTR_PARENT_ID));
  }

  private void assertAccepted(ElementValue parent, String code) throws Exception {
    NeoContext ctx = context("POST", null,
        new JSONObject().put("searchKey", code).put("parentAccountId", parent.getId()));

    assertNull(placement.prepareCreate(ctx));

    assertEquals(parent.getId(),
        ctx.getAttribute(ChartOfAccountsPlacementSupport.ATTR_PARENT_ID));
  }

  private static void assertNotPlaced(NeoResponse response, String code) throws Exception {
    assertNotNull(response);
    assertEquals(500, response.getHttpStatus());
    assertEquals(String.format(ChartOfAccountsPlacementSupport.ERR_NOT_PLACED, code),
        response.getBody().getJSONObject("error").getString("message"));
  }

  private void assertPosition(ElementValue account, ElementValue parent, long sequence) {
    TreeNode node = node(account);
    assertEquals("parent of " + account.getSearchKey(), parent.getId(), node.getReportSet());
    assertEquals("sequence of " + account.getSearchKey(), Long.valueOf(sequence),
        node.getSequenceNumber());
  }

  private static Client client() {
    return OBDal.getInstance().get(Client.class, TEST_CLIENT_ID);
  }

  private static Organization organization() {
    return OBDal.getInstance().get(Organization.class, TEST_ORG_ID);
  }

  private static Tree newTree() {
    Tree newTree = OBProvider.getInstance().get(Tree.class);
    newTree.setClient(client());
    newTree.setOrganization(OBDal.getInstance().get(Organization.class, "0"));
    newTree.setName("Placement test " + System.nanoTime());
    newTree.setTypeArea("EV");
    newTree.setAllNodes(true);
    OBDal.getInstance().save(newTree);
    return newTree;
  }

  private static Element newElement(Tree ofTree) {
    Element newElement = OBProvider.getInstance().get(Element.class);
    newElement.setClient(client());
    newElement.setOrganization(organization());
    newElement.setName(ofTree.getName());
    newElement.setType("A");
    newElement.setTree(ofTree);
    OBDal.getInstance().save(newElement);
    return newElement;
  }

  private void moveNodeToStarOrganization(ElementValue account) {
    TreeNode node = node(account);
    OBContext.setAdminMode();
    try {
      node.setOrganization(OBDal.getInstance().get(Organization.class, "0"));
      OBDal.getInstance().flush();
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /** Narrows the context to user level "  O", whose writable organizations lack "0". */
  private static void becomeLevelOUser() {
    OBDal.getInstance().flush();
    OBContext context = OBContext.getOBContext();
    context.setUserLevel("  O");
    // Adding and removing drops the cached organization lists, so the level is applied to them.
    context.addWritableOrganization("0");
    context.removeWritableOrganization("0");
    assertFalse(context.getWritableOrganizations().contains("0"));
    assertTrue(context.getWritableOrganizations().contains(TEST_ORG_ID));
  }

  private static void batchTransaction(String methodName) throws Exception {
    Method method = BatchService.class.getDeclaredMethod(methodName);
    method.setAccessible(true);
    method.invoke(null);
  }

  private ElementValue leaf(String code, ElementValue parent, long sequence) {
    return account(code, false, "S", parent.getId(), sequence);
  }

  private ElementValue account(String code, boolean summary, String level, String parentId,
      long sequence) {
    ElementValue account = OBProvider.getInstance().get(ElementValue.class);
    account.setClient(client());
    account.setOrganization(organization());
    account.setAccountingElement(element);
    account.setSearchKey(code);
    account.setName(code);
    account.setAccountType("A");
    account.setAccountSign("D");
    account.setSummaryLevel(summary);
    account.setElementLevel(level);
    OBDal.getInstance().save(account);
    OBDal.getInstance().flush();
    place(account, parentId, sequence);
    return account;
  }

  /** Puts the account's node where the test needs it, whoever created it. */
  private void place(ElementValue account, String parentId, long sequence) {
    TreeNode existing = node(account);
    // Admin mode only around the fixture: the test role cannot touch tree nodes.
    OBContext.setAdminMode(true);
    try {
      TreeNode node = existing;
      if (node == null) {
        node = OBProvider.getInstance().get(TreeNode.class);
        node.setClient(client());
        node.setOrganization(organization());
        node.setTree(tree);
        node.setNode(account.getId());
      }
      node.setReportSet(parentId);
      node.setSequenceNumber(sequence);
      OBDal.getInstance().save(node);
      OBDal.getInstance().flush();
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private TreeNode node(ElementValue account) {
    OBContext.setAdminMode(true);
    try {
      OBCriteria<TreeNode> criteria = OBDal.getInstance().createCriteria(TreeNode.class);
      criteria.add(Restrictions.eq(TreeNode.PROPERTY_TREE, tree));
      criteria.add(Restrictions.eq(TreeNode.PROPERTY_NODE, account.getId()));
      List<TreeNode> nodes = criteria.list();
      return nodes.isEmpty() ? null : nodes.get(0);
    } finally {
      OBContext.restorePreviousMode();
    }
  }
}
