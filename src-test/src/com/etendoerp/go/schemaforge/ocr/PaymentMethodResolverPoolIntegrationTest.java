/*
 *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance
 * with the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 *************************************************************************
 */

package com.etendoerp.go.schemaforge.ocr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Optional;

import org.hibernate.query.NativeQuery;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.openbravo.base.weld.test.WeldBaseTest;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.test.base.TestConstants;

import com.etendoerp.go.schemaforge.ocr.PaymentMethodResolver.Resolution;

/**
 * Real-database specs for the pool {@link PaymentMethodResolver} proposes from: only the ACTIVE
 * methods that can pay ({@code Payout_Allow = 'Y'}) of the document's client and organization tree,
 * whatever the printed text says. The filter lives in SQL, so the pick by similarity and the
 * suggestions can only prove it against real {@code fin_paymentmethod} rows: an inactive, a
 * payout-N, another client's or another branch's method that would otherwise win, tie or duplicate
 * the name must change nothing.
 *
 * <p>Nothing is committed: every fixture is inserted with native SQL on the DAL session's own
 * connection and undone by the rollback.</p>
 *
 * <p>A new class, not an extension: {@code PaymentMethodResolverTest} scripts the pool with
 * Mockito (the SQL is not executed there) and no existing integration test touches
 * {@code fin_paymentmethod} selection.</p>
 *
 * @covers com.etendoerp.go.schemaforge.ocr.PaymentMethodResolver
 */
public class PaymentMethodResolverPoolIntegrationTest extends WeldBaseTest {

  private static final String CLIENT_ID = TestConstants.Clients.FB_GRP;
  private static final String ORG_ID = TestConstants.Orgs.ESP;
  /** A branch whose tree does not include the document's organization. */
  private static final String SIBLING_ORG_ID = "2E60544D37534C0B89E765FE29BC0B43";

  private static final String TEXT = "Zorbalu Morquelia";
  private static final String NAME = "Zorbalu Morquelit";

  @Before
  public void prepareContext() {
    OBContext.clearAdminModeStack();
    OBContext.setOBContext(TestConstants.Users.ADMIN, TestConstants.Roles.FB_GRP_ADMIN, CLIENT_ID,
        ORG_ID);
  }

  @After
  public void cleanUp() {
    OBDal.getInstance().rollbackAndClose();
    OBContext.setOBContext((OBContext) null);
  }

  private static void method(String id, String name, String client, String org, String active,
      String payout) {
    String fullId = ("ETP6890PM" + id + "00000000000000000000000").substring(0, 32);
    NativeQuery<?> insert = OBDal.getInstance().getSession().createNativeQuery(
        "INSERT INTO fin_paymentmethod (fin_paymentmethod_id, ad_client_id, ad_org_id, created, "
            + "createdby, updated, updatedby, isactive, name, automatic_receipt, automatic_payment, "
            + "automatic_deposit, automatic_withdrawn, payin_allow, payout_allow, "
            + "payin_execution_type, payout_execution_type, payin_deferred, payout_deferred, "
            + "payin_ismulticurrency, payout_ismulticurrency, em_etar_isreturn, "
            + "em_psd2_is_bank_transfer, em_etabam_requiresbankacc) VALUES (:id, :client, :org, "
            + "now(), '0', now(), '0', :active, :name, 'N', 'N', 'N', 'N', 'Y', :payout, 'M', 'M', "
            + "'N', 'N', 'N', 'N', 'N', 'N', 'N')");
    insert.setParameter("id", fullId).setParameter("client", client).setParameter("org", org)
        .setParameter("active", active).setParameter("name", name).setParameter("payout", payout);
    insert.executeUpdate();
  }

  private static String id(String suffix) {
    return ("ETP6890PM" + suffix + "00000000000000000000000").substring(0, 32);
  }

  private static Resolution resolve(String text) {
    return PaymentMethodResolver.resolve(CLIENT_ID, ORG_ID, null, text, null, Optional::empty);
  }

  @Test
  public void aMethodThatShouldNotBeInThePoolNeverWinsTiesOrDuplicatesTheName() {
    method("01", NAME, CLIENT_ID, ORG_ID, "Y", "Y");
    // Would be an exact-name rule hit on the text if it were selectable.
    method("02", TEXT, CLIENT_ID, ORG_ID, "N", "Y");
    // Would tie the best score (margin 0) if it were selectable.
    method("03", "Zorbalu Morquelix", CLIENT_ID, ORG_ID, "Y", "N");
    // The same name in another client, and in a branch outside the organization tree.
    method("04", NAME, "0", "0", "Y", "Y");
    method("05", NAME, CLIENT_ID, SIBLING_ORG_ID, "Y", "Y");

    Resolution resolution = resolve(TEXT);

    assertNotNull(resolution.method());
    assertEquals(id("01"), resolution.method().id());
    assertEquals("similar", resolution.source());
    assertEquals(Integer.valueOf(80), resolution.similarity());
    List<String> suggested = resolution.suggestions().stream()
        .map(PaymentMethodResolver.Suggestion::id).toList();
    assertEquals(List.of(id("01")), suggested);
  }

  @Test
  public void onlyAnActivePayoutMethodOfTheClientAndTreeIsUsable() {
    method("01", NAME, CLIENT_ID, ORG_ID, "Y", "Y");
    method("02", NAME + " b", CLIENT_ID, ORG_ID, "N", "Y");
    method("03", NAME + " c", CLIENT_ID, ORG_ID, "Y", "N");
    method("04", NAME + " d", "0", "0", "Y", "Y");
    method("05", NAME + " e", CLIENT_ID, SIBLING_ORG_ID, "Y", "Y");
    method("06", NAME + " f", CLIENT_ID, "0", "Y", "Y");

    assertEquals(id("01"), PaymentMethodResolver.usable(CLIENT_ID, ORG_ID, id("01")).id());
    assertNull("inactive", PaymentMethodResolver.usable(CLIENT_ID, ORG_ID, id("02")));
    assertNull("payout N", PaymentMethodResolver.usable(CLIENT_ID, ORG_ID, id("03")));
    assertNull("other client", PaymentMethodResolver.usable(CLIENT_ID, ORG_ID, id("04")));
    assertNull("outside the organization tree",
        PaymentMethodResolver.usable(CLIENT_ID, ORG_ID, id("05")));
    assertEquals("the root organization is in every tree", id("06"),
        PaymentMethodResolver.usable(CLIENT_ID, ORG_ID, id("06")).id());
  }

  @Test
  public void twoUsableMethodsWithTheSameNameNeverPickBySimilarity() {
    method("01", NAME, CLIENT_ID, ORG_ID, "Y", "Y");
    method("02", NAME, CLIENT_ID, "0", "Y", "Y");

    Resolution resolution = resolve(TEXT);

    assertNull(resolution.method());
    assertEquals(2, resolution.suggestions().size());
    assertTrue(resolution.suggestions().stream().allMatch(s -> s.similarity() == 80));
  }

  @Test
  public void anExactNameOfAnActiveMethodResolvesAsPrinted() {
    method("01", NAME, CLIENT_ID, ORG_ID, "Y", "Y");

    Resolution resolution = resolve(NAME);

    assertEquals(id("01"), resolution.method().id());
    assertEquals("printed", resolution.source());
  }

  @Test
  public void theSystemDefaultIsTheFirstUsableMethodWhenNothingIsPrinted() {
    method("01", NAME, CLIENT_ID, ORG_ID, "N", "Y");
    method("02", "Zorbalu Zzz", CLIENT_ID, ORG_ID, "Y", "Y");

    Resolution resolution = PaymentMethodResolver.resolve(CLIENT_ID, ORG_ID, null, null, null,
        () -> Optional.of(id("01")));
    assertNull("an unusable default is not offered", resolution.method());

    resolution = PaymentMethodResolver.resolve(CLIENT_ID, ORG_ID, null, null, null,
        () -> Optional.of(id("02")));
    assertEquals(id("02"), resolution.method().id());
    assertEquals("default", resolution.source());
  }

  // ---------------------------------------------------------------- memory (history of the vendor)

  private static final String ELIGIBLE = "FROM c_invoice i JOIN c_doctype d ON d.c_doctype_id = "
      + "i.c_doctypetarget_id WHERE i.issotrx = 'N' AND i.docstatus IN ('CO', 'CL') AND "
      + "d.docbasetype = 'API' AND i.ad_client_id = '" + CLIENT_ID + "' ";

  @SuppressWarnings("unchecked")
  private static List<String> vendors() {
    return OBDal.getInstance().getSession().createNativeQuery("SELECT i.c_bpartner_id " + ELIGIBLE
        + "GROUP BY i.c_bpartner_id HAVING count(*) >= 6 ORDER BY i.c_bpartner_id LIMIT 2").list();
  }

  /** The vendor's eligible invoices, newest first, exactly as the memory reads them. */
  @SuppressWarnings("unchecked")
  private static List<String> invoicesOf(String vendor) {
    NativeQuery<String> query = OBDal.getInstance().getSession().createNativeQuery(
        "SELECT i.c_invoice_id " + ELIGIBLE + "AND i.c_bpartner_id = :vendor "
            + "ORDER BY i.dateinvoiced DESC, i.created DESC LIMIT 8");
    return query.setParameter("vendor", vendor).list();
  }

  private static void update(String sql, String... params) {
    NativeQuery<?> query = OBDal.getInstance().getSession().createNativeQuery(sql);
    for (int i = 0; i + 1 < params.length; i += 2) {
      query.setParameter(params[i], params[i + 1]);
    }
    query.executeUpdate();
  }

  private static void methodOf(String invoice, String method) {
    update("UPDATE c_invoice SET fin_paymentmethod_id = :method WHERE c_invoice_id = :id",
        "method", method, "id", invoice);
  }

  private static Resolution chain(String vendor, String defaultId) {
    return PaymentMethodResolver.resolve(CLIENT_ID, ORG_ID, vendor, null, null,
        () -> Optional.ofNullable(defaultId));
  }

  /** The vendors of the database may already have a card method: tests that expect none clear it. */
  private static void withoutCard(String vendor) {
    update("UPDATE c_bpartner SET po_paymentmethod_id = NULL WHERE c_bpartner_id = :id", "id",
        vendor);
  }

  private void twoUsableMethods() {
    method("A1", "Zorbalu Aaa", CLIENT_ID, ORG_ID, "Y", "Y");
    method("B1", "Zorbalu Bbb", CLIENT_ID, ORG_ID, "Y", "Y");
    method("C1", "Zorbalu Ccc", CLIENT_ID, ORG_ID, "Y", "Y");
  }

  @Test
  public void theLastThreeConfirmedPurchaseInvoicesOfTheVendorAreTheMemory() {
    twoUsableMethods();
    String vendor = vendors().get(0);
    List<String> invoices = invoicesOf(vendor);
    invoices.subList(0, 3).forEach(i -> methodOf(i, id("A1")));
    methodOf(invoices.get(3), id("B1"));

    Resolution resolution = chain(vendor, null);

    assertEquals(id("A1"), resolution.method().id());
    assertEquals("history", resolution.source());
  }

  @Test
  public void twoPlusOneFallsThroughToTheVendorCardAndThenToTheDefault() {
    twoUsableMethods();
    String vendor = vendors().get(0);
    List<String> invoices = invoicesOf(vendor);
    methodOf(invoices.get(0), id("A1"));
    methodOf(invoices.get(1), id("A1"));
    methodOf(invoices.get(2), id("B1"));
    update("UPDATE c_bpartner SET po_paymentmethod_id = :card WHERE c_bpartner_id = :id",
        "card", id("C1"), "id", vendor);

    Resolution withCard = chain(vendor, id("B1"));
    assertEquals(id("C1"), withCard.method().id());
    assertEquals("vendor", withCard.source());

    update("UPDATE c_bpartner SET po_paymentmethod_id = NULL WHERE c_bpartner_id = :id", "id",
        vendor);
    Resolution withDefault = chain(vendor, id("B1"));
    assertEquals(id("B1"), withDefault.method().id());
    assertEquals("default", withDefault.source());
  }

  @Test
  public void fewerThanThreeEligibleInvoicesDoNotApplyTheMemory() {
    twoUsableMethods();
    String vendor = vendors().get(0);
    withoutCard(vendor);
    List<String> invoices = invoicesOf(vendor);
    invoices.subList(0, 2).forEach(i -> methodOf(i, id("A1")));
    // Every other eligible invoice leaves the history: only two remain.
    update("UPDATE c_invoice SET docstatus = 'DR' WHERE c_bpartner_id = :vendor "
        + "AND issotrx = 'N' AND docstatus IN ('CO', 'CL') AND c_invoice_id NOT IN (:a, :b) "
        + "AND ad_client_id = '" + CLIENT_ID + "'", "vendor", vendor, "a", invoices.get(0), "b",
        invoices.get(1));

    assertEquals("default", chain(vendor, id("B1")).source());
  }

  @Test
  public void invoicesNotConfirmedOrNotPurchaseOrOfAnotherVendorDoNotCount() {
    twoUsableMethods();
    List<String> both = vendors();
    String vendor = both.get(0);
    String other = both.get(1);
    List<String> invoices = invoicesOf(vendor);
    // The three newest ones are not history: a draft, a sales invoice, a different method.
    methodOf(invoices.get(0), id("B1"));
    update("UPDATE c_invoice SET docstatus = 'DR' WHERE c_invoice_id = :id", "id", invoices.get(0));
    methodOf(invoices.get(1), id("B1"));
    update("UPDATE c_invoice SET issotrx = 'Y' WHERE c_invoice_id = :id", "id", invoices.get(1));
    invoicesOf(vendor).subList(0, 3).forEach(i -> methodOf(i, id("A1")));
    invoicesOf(other).subList(0, 3).forEach(i -> methodOf(i, id("C1")));

    assertEquals(id("A1"), chain(vendor, null).method().id());
    assertEquals(id("C1"), chain(other, null).method().id());
  }

  @Test
  public void aMemoryMethodThatIsNoLongerSelectableIsSkipped() {
    twoUsableMethods();
    method("D1", "Zorbalu Ddd", CLIENT_ID, ORG_ID, "N", "Y");
    String vendor = vendors().get(0);
    withoutCard(vendor);
    invoicesOf(vendor).subList(0, 3).forEach(i -> methodOf(i, id("D1")));

    assertEquals("default", chain(vendor, id("B1")).source());
  }
}
