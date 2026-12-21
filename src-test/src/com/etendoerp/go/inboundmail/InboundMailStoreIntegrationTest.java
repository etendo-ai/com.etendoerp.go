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


package com.etendoerp.go.inboundmail;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.openbravo.dal.service.OBDal;
import org.openbravo.test.base.OBBaseTest;
import org.openbravo.test.base.TestConstants;

import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;

import com.etendoerp.go.inboundmail.InboundMailStore.Organization;
import com.etendoerp.go.inboundmail.InboundMailStore.Receipt;
import com.etendoerp.go.inboundmail.InboundMailStore.State;

/**
 * @covers com.etendoerp.go.inboundmail.InboundMailStore
 * @covers com.etendoerp.go.inboundmail.InboundMailWorker
 * @covers com.etendoerp.go.inboundmail.InvoiceMailDeliveryStore
 * @covers com.etendoerp.go.inboundmail.InvoiceMailConsumer
 */
public class InboundMailStoreIntegrationTest extends OBBaseTest {
  private static final Organization SPAIN =
      new Organization(TestConstants.Clients.FB_GRP, TestConstants.Orgs.ESP);
  private static final Organization US =
      new Organization(TestConstants.Clients.FB_GRP, TestConstants.Orgs.US);
  private final InboundMailStore store = new InboundMailStore();
  private final String environment = "test-" + UUID.randomUUID();
  private Connection connection;

  @Before
  public void openTransaction() {
    setSystemAdministratorContext();
    connection = OBDal.getInstance().getConnection(false);
  }

  @After
  public void rollBack() {
    OBDal.getInstance().rollbackAndClose();
  }

  @Test
  public void reservesCurrentAndFormerAliasesForTheirOriginalOrganization() throws SQLException {
    String domain = "inbound.example.org";
    String local = "invoice." + environment.substring(5, 13);
    String original = store.enableAlias(connection, SPAIN, domain, local);
    assertThrows(InboundMailStore.AliasTaken.class,
        () -> store.enableAlias(connection, US, domain, local));
    assertEquals(local + ".2", InboundMailStore.suggestion(connection, US, domain, local));
    store.enableAlias(connection, SPAIN, domain, local + ".new");
    assertThrows(InboundMailStore.AliasTaken.class,
        () -> store.enableAlias(connection, US, domain, local));
    assertEquals(original, store.enableAlias(connection, SPAIN, domain, local));
  }

  @Test
  public void keepsStableAliasesAndRoutesOnlyToTheEnvelopeOrganization() throws SQLException {
    String spain = store.enableAlias(connection, SPAIN, "inbound.example.org");
    assertEquals(spain, store.enableAlias(connection, SPAIN, "inbound.example.org"));
    String us = store.enableAlias(connection, US, "inbound.example.org");
    assertNotEquals(spain, us);
    Receipt routed = store.register(connection, environment, notification("one", List.of(spain)));
    assertEquals(State.READY, routed.state());
    assertEquals(SPAIN, routed.organization());
    assertEquals(routed, store.register(connection, environment, notification("one", List.of(us))));

    Receipt ambiguous =
        store.register(connection, environment, notification("two", List.of(spain, us)));
    assertEquals(State.AMBIGUOUS_ALIAS, ambiguous.state());
    assertEquals("0", ambiguous.organization().orgId());
  }

  @Test
  public void reconciliationRequiresTrustedEnvelopeBeforeResolvingAnOrganization()
      throws SQLException {
    Receipt missing = store.registerMissingNotification(connection, environment, "missing",
        "mail/missing");
    assertEquals(State.MISSING_NOTIFICATION, missing.state());
    assertEquals("0", missing.organization().orgId());

    String alias = store.enableAlias(connection, SPAIN, "inbound.example.org");
    Receipt received = store.register(connection, environment,
        notification("missing", List.of(alias)));
    assertEquals(State.READY, received.state());
    assertEquals(SPAIN, received.organization());
    assertEquals(received,
        store.registerMissingNotification(connection, environment, "missing", "mail/missing"));
  }

  @Test
  public void reconciliationPreservesTerminalInvoiceFailures() throws SQLException {
    String alias = store.enableAlias(connection, SPAIN, "inbound.example.org");
    for (String state : List.of("REJECTED_INVOICE", "DELIVERY_FAILED")) {
      String id = "failure-" + state;
      store.register(connection, environment, notification(id, List.of(alias)));
      try (var update = connection.prepareStatement("""
          UPDATE etgo_mail_receipt SET receipt_state = ?
           WHERE environment_key = ? AND ses_message_id = ?
          """)) {
        update.setString(1, state);
        update.setString(2, environment);
        update.setString(3, id);
        assertEquals(1, update.executeUpdate());
      }
      Receipt receipt = store.registerMissingNotification(connection, environment, id, "mail/" + id);
      assertEquals(state, receipt.state().name());
      assertEquals(SPAIN, receipt.organization());
    }
  }

  @Test
  public void leavesUnknownRecipientsInPlatformDiagnostics() throws SQLException {
    Receipt receipt = store.register(connection, environment,
        notification("unknown", List.of("unknown@inbound.example.org")));
    assertEquals(State.INVALID_ALIAS, receipt.state());
    assertEquals("0", receipt.organization().clientId());
    assertEquals("0", receipt.organization().orgId());
    assertEquals(receipt, store.registerMissingNotification(connection, environment,
        "unknown", "mail/unknown"));
    try (var query = connection.prepareStatement("""
        SELECT count(*) FROM etgo_mail_receipt
         WHERE environment_key = ? AND ses_message_id = 'unknown'
           AND envelope_recipients IS NULL AND invoice_sender IS NULL
           AND invoice_results IS NULL AND invoice_attempts = 0
        """)) {
      query.setString(1, environment);
      try (var rows = query.executeQuery()) {
        assertTrue(rows.next());
        assertEquals(1, rows.getInt(1));
      }
    }
  }

  @Test
  public void queueAcknowledgementFollowsSuccessfulRegistration() throws SQLException {
    String alias = store.enableAlias(connection, SPAIN, "inbound.example.org");
    SqsClient queue = mock(SqsClient.class);
    Message message = Message.builder().receiptHandle("receipt").body("""
        {
          "notificationType": "Received",
          "mail": { "messageId": "sqs-id" },
          "receipt": {
            "recipients": ["%s"],
            "dmarcVerdict": { "status": "PASS" },
            "spamVerdict": { "status": "PASS" },
            "virusVerdict": { "status": "PASS" },
            "action": { "type": "S3", "bucketName": "bucket", "objectKey": "sqs-id" }
          }
        }
        """.formatted(alias)).build();
    when(queue.receiveMessage(any(ReceiveMessageRequest.class)))
        .thenReturn(ReceiveMessageResponse.builder().messages(message).build());

    worker(queue, mock(S3Client.class), write -> {
      throw new SQLException("simulated database failure");
    }).poll();
    verify(queue, never()).deleteMessage(any(DeleteMessageRequest.class));

    worker(queue, mock(S3Client.class), write -> write.run(connection)).poll();
    verify(queue).deleteMessage(any(DeleteMessageRequest.class));
    Receipt receipt =
        store.registerMissingNotification(connection, environment, "sqs-id", "mail/sqs-id");
    assertEquals(State.READY, receipt.state());
    assertEquals(SPAIN, receipt.organization());
  }

  @Test
  public void inventoryDetectsOldObjectsWithoutReplacingKnownReceipts() throws SQLException {
    String alias = store.enableAlias(connection, SPAIN, "inbound.example.org");
    store.register(connection, environment, notification("known", List.of(alias)));
    S3Client originals = mock(S3Client.class);
    Instant old = Instant.parse("2026-12-10T11:45:00Z");
    when(originals.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(
        ListObjectsV2Response.builder().isTruncated(false).contents(
            S3Object.builder().key("mail/known").lastModified(old).build(),
            S3Object.builder().key("mail/orphan").lastModified(old).build()).build());

    worker(mock(SqsClient.class), originals, write -> write.run(connection)).reconcilePage();

    try (var statement = connection.prepareStatement("""
        SELECT ses_message_id, receipt_state, ad_org_id
          FROM etgo_mail_receipt WHERE environment_key = ? ORDER BY ses_message_id
        """)) {
      statement.setString(1, environment);
      try (var rows = statement.executeQuery()) {
        assertTrue(rows.next());
        assertEquals("known", rows.getString(1));
        assertEquals(State.READY.name(), rows.getString(2));
        assertEquals(SPAIN.orgId(), rows.getString(3));
        assertTrue(rows.next());
        assertEquals("orphan", rows.getString(1));
        assertEquals(State.MISSING_NOTIFICATION.name(), rows.getString(2));
        assertEquals("0", rows.getString(3));
        assertFalse(rows.next());
      }
    }
  }

  @Test
  public void invoiceConsumerRecordsSenderAndFileRejectionsInOrganizationHistory()
      throws SQLException {
    String alias = store.enableAlias(connection, SPAIN, "inbound.example.org");
    setTestInvoiceIdentity("[\"approved@example.org\"]");
    store.register(connection, environment, notification("blocked-sender", List.of(alias)));

    S3Client originals = mock(S3Client.class);
    String original = """
        From: Other <other@example.org>
        Content-Type: text/plain
        Content-Disposition: attachment; filename=readme.txt

        No invoice.
        """;
    when(originals.getObject(any(GetObjectRequest.class))).thenAnswer(call -> original(original));
    var consumer = new InvoiceMailConsumer(config(), originals, write -> write.run(connection));
    consumer.tick();
    assertInvoiceRejection("blocked-sender", "sender_not_allowed", "other@example.org");

    setTestInvoiceIdentity("[]");
    store.register(connection, environment, notification("unsupported-file", List.of(alias)));
    consumer.tick();
    String report = assertInvoiceRejection("unsupported-file", "no_valid_attachments",
        "other@example.org");
    assertTrue(report.contains("unsupported_type"));
    assertTrue(report.contains("readme.txt"));
  }

  private void setTestInvoiceIdentity(String allowlist) throws SQLException {
    // These rejection cases must end before the intake tries to use the identity.
    try (var statement = connection.prepareStatement("""
        UPDATE etgo_mail_alias SET invoice_senders = ?, invoice_user_id = (
          SELECT ad_user_id FROM ad_user WHERE ad_client_id = ? AND isactive = 'Y'
          ORDER BY ad_user_id LIMIT 1)
         WHERE ad_org_id = ?
        """)) {
      statement.setString(1, allowlist);
      statement.setString(2, SPAIN.clientId());
      statement.setString(3, SPAIN.orgId());
      assertEquals(1, statement.executeUpdate());
    }
  }

  private String assertInvoiceRejection(String messageId, String reason, String sender)
      throws SQLException {
    try (var statement = connection.prepareStatement("""
        SELECT receipt_state, invoice_reason, invoice_sender, invoice_results, ad_org_id
          FROM etgo_mail_receipt WHERE environment_key = ? AND ses_message_id = ?
        """)) {
      statement.setString(1, environment);
      statement.setString(2, messageId);
      try (var rows = statement.executeQuery()) {
        assertTrue(rows.next());
        assertEquals("REJECTED_INVOICE", rows.getString(1));
        assertEquals(reason, rows.getString(2));
        assertEquals(sender, rows.getString(3));
        assertEquals(SPAIN.orgId(), rows.getString(5));
        return rows.getString(4);
      }
    }
  }

  private static ResponseInputStream<GetObjectResponse> original(String mail) {
    byte[] bytes = mail.replace("\n", "\r\n").getBytes(StandardCharsets.US_ASCII);
    return new ResponseInputStream<>(GetObjectResponse.builder().build(),
        AbortableInputStream.create(new ByteArrayInputStream(bytes)));
  }

  private InboundMailWorker.Config config() {
    return new InboundMailWorker.Config(environment, "queue", "bucket", "mail/", "us-east-1");
  }

  private InboundMailWorker worker(SqsClient queue, S3Client originals,
      InboundMailWorker.Database database) {
    return new InboundMailWorker(
        config(),
        queue, originals, Clock.fixed(Instant.parse("2026-12-10T12:00:00Z"), ZoneOffset.UTC),
        database);
  }

  private static SesReceipt notification(String id, List<String> recipients) {
    return new SesReceipt(id, "mail/" + id, recipients, SesReceipt.Verdict.ACCEPTED);
  }
}
