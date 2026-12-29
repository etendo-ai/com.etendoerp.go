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

import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.CLIENT_ID;
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.ID;
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.ORG_ID;
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.ROLE_ID;
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.USER_ID;
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.cif;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.base.secureApp.VariablesSecureApp;
import org.openbravo.base.weld.test.WeldBaseTest;
import org.openbravo.client.kernel.RequestContext;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.test.base.mock.HttpServletRequestMock;

import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.go.schemaforge.util.NeoExtensionIndex;

/**
 * Two confirmations of the same new supplier racing on two real database sessions (ETP-6843): the
 * creation lock of {@link InvoiceInboxCreationLock} makes the second one wait for the first one's
 * commit and only then ask again, so it finds the vendor the first one created and links to it.
 *
 * <p>Scope, honestly: the whole {@code confirm} cannot run on two threads in this harness (the
 * completion is a static mock, and Mockito static mocks are per thread; the real one posts an
 * invoice and commits sequences). What is raced for real is the part this ticket added: the
 * serialization and the second look of {@link InvoiceInboxConfirmRematch#run}, with the first
 * session creating the vendor (the work the confirmation does) and committing in between. The rows
 * are committed fixtures, removed by exact id; the counts are compared before and after.</p>
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxCreationLock
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxConfirmRematch
 * @covers com.etendoerp.go.schemaforge.ocr.InboxExistingRecords
 */
public class InvoiceInboxCreationRaceIntegrationTest extends WeldBaseTest {

  private final String marker = "etgo-race-it-" + UUID.randomUUID().toString().substring(0, 8);
  private final List<String> vendors = new ArrayList<>();
  private int counter;
  private String before;
  private MockedStatic<NeoAccessHelper> access;

  @Before
  public void prepare() {
    NeoExtensionIndex.invalidate();
    OBContext.clearAdminModeStack();
    OBContext.setOBContext(USER_ID, ROLE_ID, CLIENT_ID, ORG_ID);
    HttpServletRequestMock.setRequestMockInRequestContext(
        new VariablesSecureApp(USER_ID, CLIENT_ID, ORG_ID, ROLE_ID, "en_US"));
    before = InvoiceInboxCommittedFixtures.snapshot();
    access = Mockito.mockStatic(NeoAccessHelper.class, inv -> {
      if ("hasWindowAccess".equals(inv.getMethod().getName()) && inv.getArguments().length == 2) {
        return true;
      }
      return inv.callRealMethod();
    });
  }

  @After
  public void cleanUp() {
    access.close();
    RequestContext.get().setRequest(null);
    NeoExtensionIndex.invalidate();
    OBContext.clearAdminModeStack();
    OBContext.setOBContext(USER_ID, ROLE_ID, CLIENT_ID, ORG_ID);
    try {
      InvoiceInboxCommittedFixtures.deleteCommitted(marker, vendors, List.of());
      assertEquals("the spec left a trace in the database", before,
          InvoiceInboxCommittedFixtures.snapshot());
    } finally {
      OBDal.getInstance().rollbackAndClose();
      OBContext.setOBContext((OBContext) null);
    }
  }

  @Test
  public void theSecondConfirmationWaitsForTheFirstOneAndThenLinksToTheVendorItCreated()
      throws Exception {
    String taxId = cif(Math.abs(marker.hashCode()) % 10000000);
    String name = marker + " Proveedor, S.L.";
    String idA = document(taxId, name);
    String idB = document(spelled(taxId), name);
    String otherSupplier = document(cif(Math.abs((marker + "o").hashCode()) % 10000000),
        marker + " Otro, S.L.");
    OBDal.getInstance().commitAndClose();

    CountDownLatch firstHoldsTheLock = new CountDownLatch(1);
    CountDownLatch firstMayCreate = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(3);
    try {
      // the first confirmation asks (takes the lock), then creates the vendor and commits
      Future<String> first = pool.submit(() -> inOwnSession(() -> {
        IncomingDocument row = InvoiceInboxConfirmClaim.open(idA, "").row();
        InvoiceInboxConfirmRematch.Outcome outcome = rematch(row);
        assertNull(outcome.refusal());
        assertFalse("nobody has created the vendor yet", outcome.linkedAnything());
        firstHoldsTheLock.countDown();
        assertTrue(firstMayCreate.await(30, TimeUnit.SECONDS));
        String created = InvoiceInboxCommittedFixtures.insertVendor(CLIENT_ID, ORG_ID, name,
            taxId);
        OBDal.getInstance().commitAndClose();
        return created;
      }));
      assertTrue("the first confirmation never took the lock",
          firstHoldsTheLock.await(30, TimeUnit.SECONDS));

      // the second one of the same supplier (another spelling of the tax id) must wait
      Future<String> second = pool.submit(() -> inOwnSession(() -> {
        IncomingDocument row = InvoiceInboxConfirmClaim.open(idB, "").row();
        InvoiceInboxConfirmRematch.Outcome outcome = rematch(row);
        assertNull(outcome.refusal());
        assertTrue("it saw what the first one committed", outcome.vendorLinked());
        return new JSONObject(row.getCurrentData()).getJSONObject("header")
            .getJSONObject("vendor").getString(ID);
      }));
      // while a document of ANOTHER supplier is not held back by it
      Future<Boolean> unrelated = pool.submit(() -> inOwnSession(() -> {
        IncomingDocument row = InvoiceInboxConfirmClaim.open(otherSupplier, "").row();
        return rematch(row).refusal() == null;
      }));
      assertTrue("a different supplier does not wait", unrelated.get(20, TimeUnit.SECONDS));
      assertBlocked(second);

      firstMayCreate.countDown();
      String created = first.get(30, TimeUnit.SECONDS);
      vendors.add(created);

      assertEquals("the second confirmation linked to the first one's vendor", created,
          second.get(30, TimeUnit.SECONDS));
      assertEquals("exactly one vendor for the tax id", "1", InvoiceInboxCommittedFixtures.plain(
          "SELECT count(*) FROM c_bpartner WHERE ad_client_id = '" + CLIENT_ID + "' AND taxid = '"
              + taxId + "'"));
    } finally {
      firstMayCreate.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  public void theLockIsTheTwoKeyFormOfTheInboxNamespaceAndOnlyBlocksItsOwnKey() throws Exception {
    assertEquals("the namespace of the inbox's creation locks", 0x45544731,
        InvoiceInboxCreationLock.NAMESPACE);
    String key = "tax:" + marker;
    CountDownLatch held = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Boolean> holder = pool.submit(() -> inOwnSession(() -> {
        InvoiceInboxCreationLock.take("vendor", CLIENT_ID, key);
        held.countDown();
        return release.await(30, TimeUnit.SECONDS);
      }));
      assertTrue(held.await(30, TimeUnit.SECONDS));
      Future<List<Boolean>> probes = pool.submit(() -> inOwnSession(() -> List.of(
          tryLock("vendor", CLIENT_ID, key),
          tryLock("vendor", CLIENT_ID, "tax:other-" + marker),
          tryLock("product", CLIENT_ID, key),
          tryLock("vendor", "23C59575B9CF467C9620760EB255B389", key),
          tryOneKeyLock("invoice-inbox:vendor:" + CLIENT_ID + ":" + key))));
      List<Boolean> got = probes.get(30, TimeUnit.SECONDS);

      assertFalse("the same kind, client and key is held", got.get(0));
      assertTrue("another key is free", got.get(1));
      assertTrue("another kind is free", got.get(2));
      assertTrue("another client is free", got.get(3));
      assertTrue("a single-key lock of the same text is another lock", got.get(4));

      release.countDown();
      assertTrue(holder.get(30, TimeUnit.SECONDS));
      Future<Boolean> after = pool.submit(() -> inOwnSession(
          () -> tryLock("vendor", CLIENT_ID, key)));
      assertTrue("the end of the transaction releases it", after.get(30, TimeUnit.SECONDS));
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  // ---------------------------------------------------------------- support

  private static boolean tryLock(String kind, String clientId, String key) {
    return tryOneKey("select pg_try_advisory_xact_lock(" + InvoiceInboxCreationLock.NAMESPACE
        + ", hashtext('invoice-inbox:" + kind + ":" + clientId + ":" + key + "'))");
  }

  private static boolean tryOneKeyLock(String text) {
    return tryOneKey("select pg_try_advisory_xact_lock(hashtext('" + text + "'))");
  }

  private static boolean tryOneKey(String sql) {
    return Boolean.TRUE.equals(OBDal.getInstance().getSession().createNativeQuery(sql)
        .uniqueResult());
  }

  private static InvoiceInboxConfirmRematch.Outcome rematch(IncomingDocument row)
      throws Exception {
    return InvoiceInboxConfirmRematch.run(row, new JSONObject(row.getCurrentData()),
        InvoiceInboxReview.lookupsFor(row.getTargetType()));
  }

  /** The contender must still be waiting for the lock while the holder has not let go. */
  private static void assertBlocked(Future<?> contender) throws Exception {
    try {
      contender.get(1500, TimeUnit.MILLISECONDS);
      throw new AssertionError("the second confirmation was not held back by the lock");
    } catch (TimeoutException expected) {
      assertFalse(contender.isDone());
    }
  }

  /** The tax id written with the VAT prefix and punctuation: the same company, another spelling. */
  private static String spelled(String taxId) {
    return "ES-" + taxId.charAt(0) + "-" + taxId.substring(1, 4) + "." + taxId.substring(4);
  }

  /** A pending document with a new vendor and one new product (committed by the caller). */
  private String document(String taxId, String name) throws Exception {
    JSONObject current = InvoiceInboxCommittedFixtures.document(
        InvoiceInboxCommittedFixtures.newVendor(name, taxId), new JSONArray().put(
            InvoiceInboxCommittedFixtures.newLine("Race item " + marker + counter, 0)),
        "RACE-" + (++counter));
    return InvoiceInboxCommittedFixtures.row(CLIENT_ID, ORG_ID, "PENDING_REVIEW",
        marker + "-" + counter + ".pdf", taxId, false, false, current.toString(), null);
  }

  /**
   * Runs the task on the calling pool thread with its own session, the user's context and, at the
   * end, a rollback (the first task commits by itself before).
   */
  private <T> T inOwnSession(Callable<T> task) throws Exception {
    OBContext.clearAdminModeStack();
    OBContext.setOBContext(USER_ID, ROLE_ID, CLIENT_ID, ORG_ID);
    HttpServletRequestMock.setRequestMockInRequestContext(
        new VariablesSecureApp(USER_ID, CLIENT_ID, ORG_ID, ROLE_ID, "en_US"));
    try (MockedStatic<NeoAccessHelper> grant = Mockito.mockStatic(NeoAccessHelper.class, inv -> {
      if ("hasWindowAccess".equals(inv.getMethod().getName()) && inv.getArguments().length == 2) {
        return true;
      }
      return inv.callRealMethod();
    })) {
      return task.call();
    } finally {
      RequestContext.get().setRequest(null);
      OBDal.getInstance().rollbackAndClose();
      OBContext.setOBContext((OBContext) null);
    }
  }
}
