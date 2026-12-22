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
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.column;
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.stored;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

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

import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.go.schemaforge.util.NeoExtensionIndex;

/**
 * The REAL confirmation of two documents of the same new supplier on two threads, each with its own
 * database session (ETP-6843, CP-10): {@link InvoiceInboxConfirm#confirm} end to end (claim, the
 * second look under the creation locks, vendor and products, the invoice through the NEO create
 * pipeline, the commit) and then the real {@link InvoiceInboxSiblingRelink} of the pending third
 * document, none of it stubbed except what cannot run here.
 *
 * <p>Honest scope. Mockito static mocks are per thread, so each worker installs its own. The
 * completion ({@code ProcessInvoiceUtil.process}: posting, accounting) is replaced by a stub that
 * does what matters to the unit of work, a commit, after a pause that keeps the lock holder inside
 * its transaction long enough for the other confirmation to be waiting; the attachment copy
 * (bytes on disk), the telemetry and the timing freeze are stubbed as in
 * {@link InvoiceInboxConfirmIntegrationTest}. The invoices are therefore created and committed but
 * not posted. Everything else is real. Both documents carry the same two product names, listed in
 * opposite order, so a lock order that was not sorted would deadlock; a deadlock would surface as a
 * failed answer. The rows the specs commit are removed by exact id and the sequences are restored;
 * the counts before and after are compared.</p>
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxConfirm
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxConfirmRematch
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxCreationLock
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxSiblingRelink
 */
public class InvoiceInboxConfirmRaceIntegrationTest extends WeldBaseTest {

  private final String marker = "etgo-confirm-race-" + UUID.randomUUID().toString().substring(0, 8);
  private int counter;
  private String before;
  private List<String> sequencesBefore;

  @Before
  public void prepare() {
    NeoExtensionIndex.invalidate();
    OBContext.clearAdminModeStack();
    OBContext.setOBContext(USER_ID, ROLE_ID, CLIENT_ID, ORG_ID);
    HttpServletRequestMock.setRequestMockInRequestContext(
        new VariablesSecureApp(USER_ID, CLIENT_ID, ORG_ID, ROLE_ID, "en_US"));
    before = InvoiceInboxCommittedFixtures.snapshot();
    sequencesBefore = InvoiceInboxCommittedFixtures.sequences();
  }

  @After
  public void cleanUp() {
    RequestContext.get().setRequest(null);
    NeoExtensionIndex.invalidate();
    OBContext.clearAdminModeStack();
    OBContext.setOBContext(USER_ID, ROLE_ID, CLIENT_ID, ORG_ID);
    try {
      InvoiceInboxCommittedFixtures.deleteConfirmed(marker);
      InvoiceInboxCommittedFixtures.restoreSequences(sequencesBefore);
      assertEquals("the spec left a trace in the database", before,
          InvoiceInboxCommittedFixtures.snapshot());
    } finally {
      OBDal.getInstance().rollbackAndClose();
      OBContext.setOBContext((OBContext) null);
    }
  }

  @Test
  public void twoRealConfirmationsOfTheSameNewSupplierCreateItOnceAndTheSiblingIsRelinked()
      throws Exception {
    String taxId = cif(Math.abs(marker.hashCode()) % 10000000);
    String vendorName = marker + " Proveedor, S.L.";
    String one = marker + " Product one";
    String two = marker + " Product two";
    String idA = pending(taxId, vendorName, "RACE-A", one, two);
    String idB = pending(taxId, vendorName, "RACE-B", two, one);
    String idC = pending(taxId, vendorName, "RACE-C", one);
    OBDal.getInstance().commitAndClose();

    CountDownLatch go = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<NeoResponse> a = pool.submit(() -> confirmInOwnSession(idA, go));
      Future<NeoResponse> b = pool.submit(() -> confirmInOwnSession(idB, go));
      go.countDown();
      NeoResponse answerA = a.get(120, TimeUnit.SECONDS);
      NeoResponse answerB = b.get(120, TimeUnit.SECONDS);

      assertEquals(answerA.getBody().toString(), 200, answerA.getHttpStatus());
      assertEquals(answerB.getBody().toString(), 200, answerB.getHttpStatus());
      JSONObject winner = answerA.getBody().getBoolean("createdVendor") ? answerA.getBody()
          : answerB.getBody();
      JSONObject loser = winner == answerA.getBody() ? answerB.getBody() : answerA.getBody();
      assertTrue("one confirmation created the supplier", winner.getBoolean("createdVendor"));
      assertEquals(2, winner.getInt("createdProducts"));
      assertFalse("the creator linked nothing at confirm", winner.has("linkedAtConfirm"));
      assertFalse("the other one did not create it", loser.getBoolean("createdVendor"));
      assertEquals(0, loser.getInt("createdProducts"));
      assertTrue(loser.getJSONObject("linkedAtConfirm").getBoolean("vendor"));
      assertEquals(2, loser.getJSONObject("linkedAtConfirm").getInt("products"));

      assertEquals("CONFIRMED", column("status", idA));
      assertEquals("CONFIRMED", column("status", idB));
      assertEquals("exactly one supplier of the tax id", "1", InvoiceInboxCommittedFixtures.plain(
          "SELECT count(*) FROM c_bpartner WHERE ad_client_id = '" + CLIENT_ID + "' AND taxid = '"
              + taxId + "'"));
      for (String product : List.of(one, two)) {
        assertEquals("exactly one product named " + product, "1", InvoiceInboxCommittedFixtures
            .text("SELECT count(*) FROM m_product WHERE name = :id", product));
      }
      String vendorOfA = InvoiceInboxCommittedFixtures.text(
          "SELECT c_bpartner_id FROM c_invoice WHERE c_invoice_id = :id", column("c_invoice_id",
              idA));
      assertEquals("both invoices are the same supplier's", vendorOfA,
          InvoiceInboxCommittedFixtures.text(
              "SELECT c_bpartner_id FROM c_invoice WHERE c_invoice_id = :id",
              column("c_invoice_id", idB)));

      // the real re-link, run by the confirmation that created the supplier, after its commit
      JSONObject storedC = stored(idC);
      assertEquals("linked", storedC.getJSONObject("header").getJSONObject("vendor")
          .getString("state"));
      assertEquals(vendorOfA, storedC.getJSONObject("header").getJSONObject("vendor")
          .getString(ID));
      assertEquals("linked", storedC.getJSONArray("lines").getJSONObject(0)
          .getJSONObject("product").getString("state"));
      assertEquals("PENDING_REVIEW", column("status", idC));
    } finally {
      go.countDown();
      pool.shutdownNow();
    }
  }

  /**
   * ETP-6843 CP-01: the vendor exists and has no location at all; both documents print an address,
   * so both confirmations try to create it. The creation lock of the vendor's address makes the
   * second one wait and then find the first one's location. This is the case that used to deadlock
   * in PostgreSQL (the second confirmation held a key-share lock on the vendor row, through the FK
   * of its own incoming-document row, while it waited for the address lock whose holder needed the
   * vendor row at COMMIT, in the deferred SCD recompute): the lock order is now vendor key lock, the
   * vendor read, the address lock, the product locks. Besides both answers being 200, the server's
   * deadlock counter must not move and the PostgreSQL log must show no new "deadlock detected".
   */
  @Test
  public void twoRealConfirmationsOfDifferentDocumentsOfAnAddresslessVendorCreateOneAddress()
      throws Exception {
    String taxId = cif(Math.abs((marker + "addr").hashCode()) % 10000000);
    String vendorName = marker + " Proveedor, S.L.";
    String vendorId = InvoiceInboxCommittedFixtures.insertVendor(CLIENT_ID, ORG_ID, vendorName,
        taxId);
    String idA = linkedPending(vendorId, taxId, vendorName, "ADDR-A", marker + " Address item A");
    String idB = linkedPending(vendorId, taxId, vendorName, "ADDR-B", marker + " Address item B");
    OBDal.getInstance().commitAndClose();

    NeoResponse[] answers = confirmTogetherWithoutDeadlock(idA, idB);
    NeoResponse answerA = answers[0];
    NeoResponse answerB = answers[1];
    boolean createdByA = answerA.getBody().optBoolean("createdVendorAddress", false);
    boolean createdByB = answerB.getBody().optBoolean("createdVendorAddress", false);
    assertTrue("exactly one confirmation created the address", createdByA ^ createdByB);
    assertOneLocationBothInvoicesOnIt(vendorId, idA, idB);
    assertEquals("one supplier, never a second one", "1", InvoiceInboxCommittedFixtures.plain(
        "SELECT count(*) FROM c_bpartner WHERE ad_client_id = '" + CLIENT_ID + "' AND taxid = '"
            + taxId + "'"));
  }

  /**
   * ETP-6843 CP-10 meets CP-01: the first document still says "new supplier" (it was read before
   * the supplier existed); the second look under the creation locks links it to the supplier that
   * exists now, which has no address. It is confirmed at the same time as a document already linked
   * to that supplier. Same lock order, so no deadlock; one address on the vendor, shared by both
   * invoices, created by exactly one of the two confirmations, and the supplier is not duplicated.
   */
  @Test
  public void aStaleNewSupplierDocumentRelinkedToAnAddresslessVendorAndALinkedOneCreateOneAddress()
      throws Exception {
    String taxId = cif(Math.abs((marker + "stale").hashCode()) % 10000000);
    String vendorName = marker + " Proveedor, S.L.";
    String vendorId = InvoiceInboxCommittedFixtures.insertVendor(CLIENT_ID, ORG_ID, vendorName,
        taxId);
    String idStale = pending(taxId, vendorName, "STALE-A", marker + " Stale item");
    String idLinked = linkedPending(vendorId, taxId, vendorName, "STALE-B",
        marker + " Linked item");
    OBDal.getInstance().commitAndClose();

    NeoResponse[] answers = confirmTogetherWithoutDeadlock(idStale, idLinked);
    NeoResponse staleAnswer = answers[0];
    NeoResponse linkedAnswer = answers[1];
    assertFalse("the stale document did not create the supplier: it exists",
        staleAnswer.getBody().optBoolean("createdVendor", false));
    assertFalse(linkedAnswer.getBody().optBoolean("createdVendor", false));
    boolean createdByStale = staleAnswer.getBody().optBoolean("createdVendorAddress", false);
    boolean createdByLinked = linkedAnswer.getBody().optBoolean("createdVendorAddress", false);
    assertTrue("exactly one confirmation created the address", createdByStale ^ createdByLinked);
    assertOneLocationBothInvoicesOnIt(vendorId, idStale, idLinked);
    assertEquals("one supplier of the tax id, never a second one", "1",
        InvoiceInboxCommittedFixtures.plain("SELECT count(*) FROM c_bpartner WHERE ad_client_id = '"
            + CLIENT_ID + "' AND taxid = '" + taxId + "'"));
  }

  // ---------------------------------------------------------------- support

  /**
   * Confirms both rows at the same time, each on its own thread and session, and proves that no
   * deadlock happened: both answers are 200, {@code pg_stat_database.deadlocks} is unchanged and
   * the PostgreSQL log of the local environment (when the spec runs next to it) has no new
   * "deadlock detected" line.
   */
  private NeoResponse[] confirmTogetherWithoutDeadlock(String idA, String idB) throws Exception {
    long deadlocksBefore = deadlocks();
    long commitsBefore = commits();
    long logBefore = pgLogDeadlockLines();
    CountDownLatch go = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<NeoResponse> a = pool.submit(() -> confirmInOwnSession(idA, go));
      Future<NeoResponse> b = pool.submit(() -> confirmInOwnSession(idB, go));
      go.countDown();
      NeoResponse answerA = a.get(120, TimeUnit.SECONDS);
      NeoResponse answerB = b.get(120, TimeUnit.SECONDS);
      assertEquals(answerA.getBody().toString(), 200, answerA.getHttpStatus());
      assertEquals(answerB.getBody().toString(), 200, answerB.getHttpStatus());
      // the statistics are reported by the backends with a short delay: wait until the commits of both
      // confirmations show in them (every counter of a backend is reported together), up to a bound
      InvoiceInboxCommittedFixtures.awaitCondition(() -> commits() >= commitsBefore + 2, 10_000);
      assertEquals("PostgreSQL reported a deadlock", deadlocksBefore, deadlocks());
      assertEquals("the PostgreSQL log has a new deadlock", logBefore, pgLogDeadlockLines());
      return new NeoResponse[] { answerA, answerB };
    } finally {
      go.countDown();
      pool.shutdownNow();
    }
  }

  private void assertOneLocationBothInvoicesOnIt(String vendorId, String idA, String idB)
      throws Exception {
    assertEquals("exactly one location for the vendor", "1", InvoiceInboxCommittedFixtures.text(
        "SELECT count(*) FROM c_bpartner_location WHERE c_bpartner_id = :id", vendorId));
    String location = InvoiceInboxCommittedFixtures.text(
        "SELECT c_bpartner_location_id FROM c_bpartner_location WHERE c_bpartner_id = :id",
        vendorId);
    for (String id : List.of(idA, idB)) {
      assertEquals("CONFIRMED", column("status", id));
      assertEquals("both invoices use the one location", location,
          InvoiceInboxCommittedFixtures.text(
              "SELECT c_bpartner_location_id FROM c_invoice WHERE c_invoice_id = :id",
              column("c_invoice_id", id)));
    }
  }

  /** The transactions PostgreSQL has counted as committed for this database (read in a fresh transaction). */
  private long commits() {
    OBDal.getInstance().rollbackAndClose();
    long value = Long.parseLong(InvoiceInboxCommittedFixtures.plain(
        "SELECT xact_commit FROM pg_stat_database WHERE datname = current_database()"));
    OBDal.getInstance().rollbackAndClose();
    return value;
  }

  /** Whether a backend of this database is waiting for a lock somebody else holds. */
  private static boolean aBackendWaitsForALock() {
    return Long.parseLong(InvoiceInboxCommittedFixtures.plain(
        "SELECT count(*) FROM pg_locks l JOIN pg_database d ON d.oid = l.database"
            + " WHERE NOT l.granted AND d.datname = current_database()")) > 0;
  }

  /** The deadlocks PostgreSQL has counted for this database (read in a fresh transaction). */
  private long deadlocks() {
    OBDal.getInstance().rollbackAndClose();
    long value = Long.parseLong(InvoiceInboxCommittedFixtures.plain(
        "SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()"));
    OBDal.getInstance().rollbackAndClose();
    return value;
  }

  /** The "deadlock detected" lines of the local environment's PostgreSQL log; 0 when there is none to read. */
  private long pgLogDeadlockLines() throws java.io.IOException {
    java.nio.file.Path log = java.nio.file.Paths.get("build", "local-env", "pg.log");
    if (!java.nio.file.Files.isReadable(log)) {
      return 0;
    }
    try (java.util.stream.Stream<String> lines = java.nio.file.Files.lines(log,
        java.nio.charset.StandardCharsets.ISO_8859_1)) {
      return lines.filter(line -> line.contains("deadlock detected")).count();
    }
  }

  /** A pending document of the supplier with a new product per name, in the order given. */
  private String pending(String taxId, String vendorName, String number, String... products)
      throws Exception {
    JSONArray lines = new JSONArray();
    for (int i = 0; i < products.length; i++) {
      lines.put(InvoiceInboxCommittedFixtures.newLine(products[i], i));
    }
    JSONObject current = InvoiceInboxCommittedFixtures.document(
        InvoiceInboxCommittedFixtures.newVendor(vendorName, taxId), lines, number);
    return InvoiceInboxCommittedFixtures.row(CLIENT_ID, ORG_ID, "PENDING_REVIEW",
        marker + "-" + (++counter) + ".pdf", taxId, false, false, current.toString(),
        InvoiceInboxCommittedFixtures.extraction(products));
  }

  /** A pending document whose vendor is LINKED to an existing vendor that has no location at all. */
  private String linkedPending(String vendorId, String taxId, String vendorName, String number,
      String product) throws Exception {
    JSONObject vendor = InvoiceInboxCommittedFixtures.newVendor(vendorName, taxId)
        .put("state", "linked").put(ID, vendorId).put("matchedBy", "taxId")
        .put("addressState", "MISSING");
    JSONObject current = InvoiceInboxCommittedFixtures.document(vendor, new JSONArray()
        .put(InvoiceInboxCommittedFixtures.newLine(product, 0)), number);
    return InvoiceInboxCommittedFixtures.row(CLIENT_ID, ORG_ID, "PENDING_REVIEW",
        marker + "-" + (++counter) + ".pdf", taxId, false, false, current.toString(),
        InvoiceInboxCommittedFixtures.extraction(product));
  }

  /** Confirms the row on the calling thread with its own session and the stubs a worker needs. */
  private NeoResponse confirmInOwnSession(String rowId, CountDownLatch go) throws Exception {
    assertTrue(go.await(30, TimeUnit.SECONDS));
    return inOwnSession(() -> InvoiceInboxConfirm.confirm(rowId, null));
  }

  private <T> T inOwnSession(Callable<T> task) throws Exception {
    OBContext.clearAdminModeStack();
    OBContext.setOBContext(USER_ID, ROLE_ID, CLIENT_ID, ORG_ID);
    HttpServletRequestMock.setRequestMockInRequestContext(
        new VariablesSecureApp(USER_ID, CLIENT_ID, ORG_ID, ROLE_ID, "en_US"));
    try (MockedStatic<NeoAccessHelper> access = Mockito.mockStatic(NeoAccessHelper.class, inv -> {
      if ("hasWindowAccess".equals(inv.getMethod().getName()) && inv.getArguments().length == 2) {
        return true;
      }
      return inv.callRealMethod();
    });
        MockedStatic<InvoiceCompletionService> completion = Mockito
            .mockStatic(InvoiceCompletionService.class);
        MockedStatic<InvoiceInboxConfirmAttachment> attachment = Mockito
            .mockStatic(InvoiceInboxConfirmAttachment.class);
        MockedStatic<InvoiceInboxTelemetry> telemetry = Mockito
            .mockStatic(InvoiceInboxTelemetry.class);
        MockedStatic<InvoiceInboxTiming> timing = Mockito.mockStatic(InvoiceInboxTiming.class,
            inv -> "freezeAtConfirm".equals(inv.getMethod().getName())
                ? InvoiceInboxTiming.Times.NONE : inv.callRealMethod())) {
      // the real completion commits what the unit wrote; the wait keeps the holder of the locks inside
      // its transaction until the other confirmation is really waiting for them (a bound passes when
      // nobody ever needs them)
      completion.when(() -> InvoiceCompletionService.completeInvoiceOrThrow(anyString(), any()))
          .thenAnswer(inv -> {
            InvoiceInboxCommittedFixtures.awaitCondition(
                InvoiceInboxConfirmRaceIntegrationTest::aBackendWaitsForALock, 2_000);
            OBDal.getInstance().commitAndClose();
            return null;
          });
      return task.call();
    } finally {
      RequestContext.get().setRequest(null);
      OBDal.getInstance().rollbackAndClose();
      OBContext.setOBContext((OBContext) null);
    }
  }
}
