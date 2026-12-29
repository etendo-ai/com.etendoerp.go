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

package com.etendoerp.go.schemaforge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.servlet.http.Part;

import org.codehaus.jettison.json.JSONObject;
import org.hibernate.query.NativeQuery;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.base.weld.test.WeldBaseTest;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.Role;
import org.openbravo.model.ad.access.RoleOrganization;
import org.openbravo.model.ad.access.User;
import org.openbravo.model.ad.access.UserRoles;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.ad.utility.Attachment;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.test.base.TestConstants;

import com.etendoerp.go.schemaforge.data.IncomingDocument;

/**
 * Real-database specs for {@link InvoiceInboxIntake}: what is actually <em>committed</em> for an
 * uploaded file. A mock cannot prove that the {@code PROCESSING} row and the main attachment
 * commit together or not at all, that a rejected file leaves nothing behind, or that a commit that
 * closes the Hibernate session does not break the next file.
 *
 * <p><b>Why {@code WeldBaseTest}.</b> The attachment store resolves the core's
 * {@code AttachImplementationManager} through CDI ({@code NeoAttachmentsHelper.getAttachManager()}
 * via {@code WeldUtils}); under a plain {@code OBBaseTest} there is no container and every store
 * call would answer 500. {@code WeldBaseTest} installs the bean manager in its own
 * {@code setUp()}, so the {@code @Before} below must not be named {@code setUp}.
 *
 * <p>The fixture is the F&amp;B group client and its Spain organization from the sample data
 * ({@link TestConstants}); nothing here depends on records that exist only in a local database. The
 * {@code ETGO_InvoiceInbox*} {@code AD_MESSAGE} texts are never asserted: a refusal is identified by
 * its code, and the code falls back to the English default when the row is not installed.
 *
 * <p><b>Cleanup is explicit, not a rollback.</b> Every accepted file commits, so each fixture file
 * name carries a per-run marker and {@link #deleteCommittedFixtures()} removes the attachments (and
 * their bytes, through the core's attachment manager) and then the rows.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxIntake
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxProcessor
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxEmailIntake
 */
public class InvoiceInboxIntakeIntegrationTest extends WeldBaseTest {

  private static final String CLIENT_ID = TestConstants.Clients.FB_GRP;
  private static final String ORG_ID = TestConstants.Orgs.ESP;

  /** Prefix of every fixture file name, unique per run, so cleanup is exact. */
  private final String marker = "etgo-inbox-it-" + UUID.randomUUID().toString().substring(0, 8) + "-";

  private String technicalUserId;
  private String technicalAssignmentId;
  private String technicalRoleId;
  private String technicalRoleAccessId;

  @Before
  public void prepareContext() {
    OBContext.clearAdminModeStack();
    login();
  }

  @After
  public void cleanUp() {
    try {
      deleteCommittedFixtures();
      deleteTechnicalUser();
    } finally {
      OBDal.getInstance().rollbackAndClose();
      OBContext.setOBContext((OBContext) null);
    }
  }

  @Test
  public void twoFilesInSequenceEachCommitAProcessingRowWithItsMainAttachment() {
    long invoicesBefore = count("SELECT count(*) FROM c_invoice");

    InvoiceInboxIntake.Result first = ingest(pdf("first.pdf"));
    login(); // the previous commit closed the session: the next file starts from a fresh one
    InvoiceInboxIntake.Result second = ingest(pdf("second.pdf"));

    assertTrue(String.valueOf(first.getCode()), first.isAccepted());
    assertTrue(String.valueOf(second.getCode()), second.isAccepted());
    assertNotEquals(first.getIncomingDocumentId(), second.getIncomingDocumentId());

    login();
    for (InvoiceInboxIntake.Result result : List.of(first, second)) {
      assertRowIsProcessing(result.getIncomingDocumentId(), result.getFileName());
      assertEquals("exactly one main attachment per row", 1L, count(
          "SELECT count(*) FROM c_file WHERE ad_table_id = :t AND ad_record_id = :r "
              + "AND em_etgo_ispreviewmain = 'Y'", "t", tableId(), "r",
          result.getIncomingDocumentId()));
      assertEquals("no attachment besides the main one", 1L, count(
          "SELECT count(*) FROM c_file WHERE ad_table_id = :t AND ad_record_id = :r", "t",
          tableId(), "r", result.getIncomingDocumentId()));
    }
    assertEquals("the inbox never creates an invoice", invoicesBefore,
        count("SELECT count(*) FROM c_invoice"));
  }

  @Test
  public void aContentMismatchLeavesNoRowAndNoAttachment() {
    long invoicesBefore = count("SELECT count(*) FROM c_invoice");
    String name = marker + "not-really-a-pdf.pdf";

    InvoiceInboxIntake.Result result = ingest(part(name, "this is plain text, not a PDF".getBytes(
        StandardCharsets.UTF_8)));

    assertFalse(result.isAccepted());
    assertEquals("invalid_content", result.getCode());
    login();
    assertEquals("a refused file must leave no row", 0L,
        count("SELECT count(*) FROM etgo_incoming_document WHERE file_name = :n", "n", name));
    assertEquals("nor an attachment", 0L, count("SELECT count(*) FROM c_file WHERE name = :n",
        "n", name));
    assertEquals(invoicesBefore, count("SELECT count(*) FROM c_invoice"));
  }

  @Test
  public void aRefusedFileBetweenTwoGoodOnesDoesNotAffectThem() {
    InvoiceInboxIntake.Result before = ingest(pdf("before.pdf"));
    login();
    InvoiceInboxIntake.Result refused = ingest(part(marker + "fake.pdf",
        "plain text".getBytes(StandardCharsets.UTF_8)));
    login();
    InvoiceInboxIntake.Result after = ingest(pdf("after.pdf"));

    assertTrue(String.valueOf(before.getCode()), before.isAccepted());
    assertEquals("invalid_content", refused.getCode());
    assertTrue(String.valueOf(after.getCode()), after.isAccepted());
    login();
    assertEquals("only the two good files were persisted", 2L, count(
        "SELECT count(*) FROM etgo_incoming_document WHERE file_name LIKE :p", "p", marker + "%"));
    assertRowIsProcessing(before.getIncomingDocumentId(), before.getFileName());
    assertRowIsProcessing(after.getIncomingDocumentId(), after.getFileName());
  }

  @Test
  public void retryOfAcceptedEmailReturnsCommittedDocumentWithoutOpeningAttachment() {
    Part file = pdf("email.pdf");
    InvoiceInboxIntake.EmailDelivery delivery = new InvoiceInboxIntake.EmailDelivery(
        "integration-test", marker, "1.2", "supplier@example.org");

    OBContext.setAdminMode(false);
    InvoiceInboxIntake.Result first;
    try {
      first = InvoiceInboxIntake.ingestEmail(file::getInputStream, file.getSize(),
          file.getSubmittedFileName(), CLIENT_ID, ORG_ID, delivery);
    } finally {
      OBContext.restorePreviousMode();
    }
    assertTrue(String.valueOf(first.getCode()), first.isAccepted());

    login();
    InvoiceInboxIntake.Result retry = InvoiceInboxIntake.ingestEmail(() -> {
      throw new AssertionError("An accepted delivery must not open the attachment again");
    }, file.getSize(), file.getSubmittedFileName(), CLIENT_ID, ORG_ID, delivery);

    assertEquals(first.getIncomingDocumentId(), retry.getIncomingDocumentId());
    assertEquals(1L, count("SELECT count(*) FROM etgo_incoming_document"
        + " WHERE etgo_incoming_document_id = :id AND source = 'EMAIL' AND sender = :sender",
        "id", first.getIncomingDocumentId(), "sender", delivery.sender()));
    assertEquals(1L, count("SELECT count(*) FROM c_file WHERE ad_table_id = :t AND ad_record_id = :r",
        "t", tableId(), "r", first.getIncomingDocumentId()));
  }

  @Test
  public void concurrentEmailDeliveriesCommitOneDocumentAndAttachment() throws Exception {
    Part file = pdf("concurrent.pdf");
    InvoiceInboxIntake.EmailDelivery delivery = new InvoiceInboxIntake.EmailDelivery(
        "integration-test", marker, "1", "supplier@example.org");
    CyclicBarrier start = new CyclicBarrier(2);
    Callable<InvoiceInboxIntake.Result> ingest = () -> {
      login();
      OBContext.setAdminMode(false);
      try {
        start.await(10, TimeUnit.SECONDS);
        return InvoiceInboxIntake.ingestEmail(file::getInputStream, file.getSize(),
            file.getSubmittedFileName(), CLIENT_ID, ORG_ID, delivery);
      } finally {
        OBContext.restorePreviousMode();
        OBDal.getInstance().rollbackAndClose();
        OBContext.setOBContext((OBContext) null);
      }
    };

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<InvoiceInboxIntake.Result> first = executor.submit(ingest);
      Future<InvoiceInboxIntake.Result> second = executor.submit(ingest);
      InvoiceInboxIntake.Result accepted = first.get(30, TimeUnit.SECONDS);
      InvoiceInboxIntake.Result deduplicated = second.get(30, TimeUnit.SECONDS);
      assertTrue(String.valueOf(accepted.getCode()), accepted.isAccepted());
      assertEquals(accepted.getIncomingDocumentId(), deduplicated.getIncomingDocumentId());
      assertEquals(1L, count("SELECT count(*) FROM etgo_incoming_document WHERE file_name = :n",
          "n", file.getSubmittedFileName()));
      assertEquals(1L, count("SELECT count(*) FROM c_file WHERE ad_table_id = :t AND ad_record_id = :r",
          "t", tableId(), "r", accepted.getIncomingDocumentId()));
    } finally {
      executor.shutdownNow();
    }
  }

  @Test(expected = IllegalArgumentException.class)
  public void emailIntakeRequiresTheResolvedOrganizationContext() {
    InvoiceInboxIntake.EmailDelivery delivery = new InvoiceInboxIntake.EmailDelivery(
        "integration-test", marker, "1", "supplier@example.org");
    InvoiceInboxIntake.ingestEmail(() -> {
      throw new AssertionError("A mismatched context must not open the attachment");
    }, 1L, marker + "wrong-org.pdf", CLIENT_ID, TestConstants.Orgs.US, delivery);
  }

  @Test
  public void emailAttachmentRunsThroughTheWorkerWithItsOrganizationRole() throws Exception {
    createTechnicalUser();
    Part file = pdf("worker.pdf");
    InvoiceInboxEmailIntake.Outcome result;
    // Drive OCR with a controlled provider after the actual entry point commits the attachment.
    try (var processor = mockStatic(InvoiceInboxProcessor.class)) {
      result = InvoiceInboxEmailIntake.accept(
          new InvoiceInboxEmailIntake.DeliveryContext(CLIENT_ID, ORG_ID, technicalUserId,
              "integration-test", marker, "1", "supplier@example.org"),
          file.getSubmittedFileName(), file.getInputStream().readAllBytes());
      String id = result.incomingDocumentId();
      assertTrue(String.valueOf(result.rejectionCode()), id != null);
      processor.verify(() -> InvoiceInboxProcessor.submit(id));
    }

    JSONObject answer = new JSONObject().put("answer", new JSONObject()
        .put("vendor_name", "ETP-6522 fixture supplier").put("document_no", marker)
        .put("invoice_date", "2026-12-10").put("total_amount", 121));
    InvoiceInboxProcessor processor = new InvoiceInboxProcessor(new InvoiceInboxWorkStore(),
        (attachment, type) -> {
          OBContext context = OBContext.getOBContext();
          assertEquals(technicalUserId, context.getUser().getId());
          assertEquals(technicalRoleId, context.getRole().getId());
          assertEquals(CLIENT_ID, context.getCurrentClient().getId());
          assertEquals(ORG_ID, context.getCurrentOrganization().getId());
          assertFalse(Arrays.asList(context.getReadableOrganizations()).contains(TestConstants.Orgs.US));
          assertTrue(attachment.isFile());
          return answer;
        }, (task, seconds) -> { throw new AssertionError("Unexpected OCR retry"); });
    processor.runOne(result.incomingDocumentId());

    login();
    assertEquals(1L, count("SELECT count(*) FROM etgo_incoming_document"
        + " WHERE etgo_incoming_document_id = :id AND createdby = :uid AND source = 'EMAIL'"
        + " AND extracted_data IS NOT NULL AND current_data IS NOT NULL AND processed_at IS NOT NULL",
        "id", result.incomingDocumentId(), "uid", technicalUserId));
  }

  private void createTechnicalUser() {
    OBContext.setAdminMode(false);
    try {
      OBDal dal = OBDal.getInstance();
      Client client = dal.get(Client.class, CLIENT_ID);
      Organization org = dal.get(Organization.class, ORG_ID);
      Organization star = dal.get(Organization.class, TestConstants.Orgs.MAIN);
      Role role = OBProvider.getInstance().get(Role.class);
      role.setClient(client);
      role.setOrganization(star);
      role.setName(marker + "technical role");
      role.setUserLevel("  O");
      role.setManual(true);
      role.setClientAdmin(false);
      dal.save(role);
      RoleOrganization access = OBProvider.getInstance().get(RoleOrganization.class);
      access.setClient(client);
      access.setOrganization(org);
      access.setRole(role);
      access.setOrgAdmin(false);
      dal.save(access);

      User user = OBProvider.getInstance().get(User.class);
      user.setClient(client);
      user.setOrganization(star);
      user.setName(marker + "technical");
      user.setDefaultRole(role);
      user.setDefaultOrganization(org);
      dal.save(user);

      UserRoles assignment = OBProvider.getInstance().get(UserRoles.class);
      assignment.setClient(client);
      assignment.setOrganization(user.getOrganization());
      assignment.setRole(role);
      assignment.setUserContact(user);
      dal.save(assignment);
      dal.commitAndClose();
      technicalUserId = user.getId();
      technicalAssignmentId = assignment.getId();
      technicalRoleId = role.getId();
      technicalRoleAccessId = access.getId();
    } catch (RuntimeException e) {
      OBDal.getInstance().rollbackAndClose();
      throw e;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private void deleteTechnicalUser() {
    if (technicalUserId == null) {
      return;
    }
    login();
    OBContext.setAdminMode(false);
    try {
      OBDal dal = OBDal.getInstance();
      dal.remove(dal.get(UserRoles.class, technicalAssignmentId));
      dal.remove(dal.get(User.class, technicalUserId));
      dal.remove(dal.get(RoleOrganization.class, technicalRoleAccessId));
      dal.remove(dal.get(Role.class, technicalRoleId));
      dal.commitAndClose();
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  @Test
  public void aNewRowIsMeasuredFromTheStartWithTheExtractionClockRunning() {
    InvoiceInboxIntake.Result result = ingest(pdf("timed.pdf"));

    assertTrue(String.valueOf(result.getCode()), result.isAccepted());
    login();
    String id = result.getIncomingDocumentId();
    assertEquals("extraction time starts at 0 (not NULL: NULL means not measured)", 1L, count(
        "SELECT count(*) FROM etgo_incoming_document WHERE etgo_incoming_document_id = :id"
            + " AND extraction_seconds = 0", "id", id));
    assertEquals("review time starts at 0", 1L, count(
        "SELECT count(*) FROM etgo_incoming_document WHERE etgo_incoming_document_id = :id"
            + " AND review_seconds = 0", "id", id));
    assertEquals("the total is written once, at the confirmation", 1L, count(
        "SELECT count(*) FROM etgo_incoming_document WHERE etgo_incoming_document_id = :id"
            + " AND processing_seconds IS NULL", "id", id));
    assertEquals("the clock was started on the database clock, in the ingest transaction", 1L,
        count("SELECT count(*) FROM etgo_incoming_document WHERE etgo_incoming_document_id = :id"
            + " AND extraction_started IS NOT NULL AND extraction_started <= now()"
            + " AND extraction_started > now() - interval '5 minutes'", "id", id));
  }

  @Test
  public void aRefusedFileLeavesNoRowSoNoClockEither() {
    String name = marker + "refused-clock.pdf";

    InvoiceInboxIntake.Result result = ingest(part(name, "plain text".getBytes(
        StandardCharsets.UTF_8)));

    assertFalse(result.isAccepted());
    login();
    assertEquals(0L, count("SELECT count(*) FROM etgo_incoming_document WHERE file_name = :n"
        + " AND extraction_started IS NOT NULL", "n", name));
  }

  // ---------------------------------------------------------------- helpers

  /** Installs the F&B group admin context; also what a commit's closed session needs next. */
  private static void login() {
    OBContext.setOBContext(TestConstants.Users.ADMIN, TestConstants.Roles.FB_GRP_ADMIN, CLIENT_ID,
        ORG_ID);
  }

  /** Runs the intake the way the NEO built-in path does: in admin mode. */
  private static InvoiceInboxIntake.Result ingest(Part part) {
    OBContext.setAdminMode(false);
    try {
      return InvoiceInboxIntake.ingest(part, part.getSubmittedFileName(), CLIENT_ID, ORG_ID);
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private Part pdf(String shortName) {
    byte[] content = ("%PDF-1.4\n1 0 obj\n<< /Type /Catalog >>\nendobj\ntrailer\n<< /Root 1 0 R >>\n"
        + "%%EOF\n" + shortName).getBytes(StandardCharsets.UTF_8);
    return part(marker + shortName, content);
  }

  private static Part part(String submittedName, byte[] content) {
    Part part = mock(Part.class);
    when(part.getSubmittedFileName()).thenReturn(submittedName);
    when(part.getSize()).thenReturn((long) content.length);
    try {
      when(part.getInputStream()).thenReturn(new ByteArrayInputStream(content));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    return part;
  }

  private void assertRowIsProcessing(String id, String fileName) {
    NativeQuery query = OBDal.getInstance().getSession().createNativeQuery(
        "SELECT status, source, target_type, adjusted, reviewed, createdby, file_name, "
            + "ad_client_id, ad_org_id, processing_attempts, processing_lease, processed_at "
            + "FROM etgo_incoming_document "
            + "WHERE etgo_incoming_document_id = :id");
    query.setParameter("id", id);
    Object[] row = (Object[]) query.uniqueResult();
    assertTrue("the row " + id + " is committed", row != null);
    // CHAR(1) columns come back as Character, VARCHAR as String: compare as text either way.
    assertEquals("PROCESSING", String.valueOf(row[0]));
    assertEquals("UPLOAD", String.valueOf(row[1]));
    assertEquals("PURCHASE_INVOICE", String.valueOf(row[2]));
    assertEquals("N", String.valueOf(row[3]));
    assertEquals("N", String.valueOf(row[4]));
    assertEquals("the audit user is filled by the DAL, not set by the intake",
        TestConstants.Users.ADMIN, String.valueOf(row[5]));
    assertEquals(fileName, String.valueOf(row[6]));
    assertEquals(CLIENT_ID, String.valueOf(row[7]));
    assertEquals(ORG_ID, String.valueOf(row[8]));
    // ETP-6048: waiting for the worker: no pass yet, no lease, not processed.
    assertEquals("no pass has run", 0L, ((Number) row[9]).longValue());
    assertEquals("nobody holds the row", null, row[10]);
    assertEquals("it has not been processed", null, row[11]);
  }

  private static String tableId() {
    NativeQuery query = OBDal.getInstance().getSession().createNativeQuery(
        "SELECT ad_table_id FROM ad_table WHERE upper(tablename) = upper(:t)");
    query.setParameter("t", IncomingDocument.TABLE_NAME);
    return (String) query.uniqueResult();
  }

  /** A count query; {@code namesAndValues} alternate parameter name and value. */
  private static long count(String sql, Object... namesAndValues) {
    NativeQuery query = OBDal.getInstance().getSession().createNativeQuery(sql);
    for (int i = 0; i + 1 < namesAndValues.length; i += 2) {
      query.setParameter((String) namesAndValues[i], namesAndValues[i + 1]);
    }
    return ((Number) query.uniqueResult()).longValue();
  }

  /**
   * Removes everything this run committed: the attachments (through the core's manager, so the
   * stored bytes go too), then the rows. Every step is best effort so one failure cannot strand
   * the rest.
   */
  @SuppressWarnings("unchecked")
  private void deleteCommittedFixtures() {
    login();
    OBContext.setAdminMode(false);
    try {
      NativeQuery rows = OBDal.getInstance().getSession().createNativeQuery(
          "SELECT etgo_incoming_document_id FROM etgo_incoming_document WHERE file_name LIKE :p");
      rows.setParameter("p", marker + "%");
      List<String> ids = rows.list();
      for (String id : ids) {
        NativeQuery files = OBDal.getInstance().getSession().createNativeQuery(
            "SELECT c_file_id FROM c_file WHERE ad_table_id = :t AND ad_record_id = :r");
        files.setParameter("t", tableId());
        files.setParameter("r", id);
        for (String fileId : (List<String>) files.list()) {
          Attachment attachment = OBDal.getInstance().get(Attachment.class, fileId);
          if (attachment != null) {
            NeoAttachmentsHelper.getAttachManager().delete(attachment);
          }
        }
      }
      OBDal.getInstance().flush();
      NativeQuery delete = OBDal.getInstance().getSession().createNativeQuery(
          "DELETE FROM etgo_incoming_document WHERE file_name LIKE :p");
      delete.setParameter("p", marker + "%");
      delete.executeUpdate();
      OBDal.getInstance().commitAndClose();
    } finally {
      OBContext.restorePreviousMode();
    }
  }
}
