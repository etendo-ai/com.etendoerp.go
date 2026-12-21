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

import java.io.IOException;
import java.io.InputStream;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicReference;

import javax.mail.MessagingException;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;

import com.etendoerp.go.inboundmail.InboundMailWorker.Config;
import com.etendoerp.go.inboundmail.InboundMailWorker.Database;
import com.etendoerp.go.inboundmail.InvoiceMailDeliveryStore.Delivery;
import com.etendoerp.go.schemaforge.InvoiceInboxEmailIntake;
import com.etendoerp.go.schemaforge.InvoiceInboxEmailIntake.DeliveryContext;
import com.etendoerp.go.schemaforge.InvoiceInboxEmailIntake.Outcome;

/** Consumes only messages accepted and scoped by Platform. */
final class InvoiceMailConsumer {
  private static final Logger LOG = LogManager.getLogger(InvoiceMailConsumer.class);
  private static final int MAX_ATTACHMENTS = 20;
  private static final String REJECTED_INVOICE = "REJECTED_INVOICE";
  private final Config config;
  private final S3Client originals;
  private final Database database;
  private final InvoiceMailDeliveryStore store = new InvoiceMailDeliveryStore();

  InvoiceMailConsumer(Config config, S3Client originals, Database database) {
    this.config = config;
    this.originals = originals;
    this.database = database;
  }

  void tick() {
    AtomicReference<Delivery> claim = new AtomicReference<>();
    try {
      database.commit(connection -> {
        store.expireExhausted(connection, config.environment());
        store.claim(connection, config.environment()).ifPresent(claim::set);
      });
      if (claim.get() != null) {
        consume(claim.get());
      }
    } catch (SQLException | IOException | JSONException | RuntimeException e) {
      LOG.warn("Invoice mail delivery will retry ({})", e.getClass().getSimpleName());
    }
  }

  private void consume(Delivery delivery) throws SQLException, IOException, JSONException {
    if (!(config.prefix() + delivery.messageId()).equals(delivery.objectKey())) {
      complete(delivery, REJECTED_INVOICE, null, null, "invalid_object_key");
      return;
    }
    InboundMimeMessage original;
    try (InputStream stream = originals.getObject(GetObjectRequest.builder()
        .bucket(config.bucket()).key(delivery.objectKey()).build())) {
      original = InboundMimeMessage.parse(stream);
    } catch (InboundMimeMessage.Rejected e) {
      complete(delivery, REJECTED_INVOICE, null, null, e.getMessage());
      return;
    } catch (MessagingException e) {
      complete(delivery, REJECTED_INVOICE, null, null, "invalid_mime");
      return;
    }
    if (!allowed(original.sender(), delivery.senderAllowlist())) {
      complete(delivery, REJECTED_INVOICE, original.sender(), null, "sender_not_allowed");
      return;
    }
    consumeAttachments(delivery, original);
  }

  private void consumeAttachments(Delivery delivery, InboundMimeMessage original)
      throws IOException, SQLException, JSONException {
    JSONArray results = new JSONArray();
    int accepted = 0;
    int seen = 0;
    for (InboundMimeMessage.Attachment attachment : original.attachments()) {
      Outcome outcome = ++seen > MAX_ATTACHMENTS
          ? reject(attachment, "attachment_count_limit")
          : accept(delivery, original.sender(), attachment);
      if (outcome.incomingDocumentId() != null) {
        accepted++;
      }
      results.put(new JSONObject().put("part", attachment.path())
          .put("fileName", outcome.fileName())
          .put("documentId", outcome.incomingDocumentId())
          .put("reason", outcome.rejectionCode()));
      String progress = results.toString();
      database.commit(connection -> store.recordProgress(connection, delivery, original.sender(),
          progress));
    }
    complete(delivery, accepted == 0 ? REJECTED_INVOICE : "DELIVERED", original.sender(),
        results.toString(), accepted == 0 ? "no_valid_attachments" : null);
  }

  private Outcome accept(Delivery delivery, String sender, InboundMimeMessage.Attachment attachment)
      throws IOException {
    if (!InvoiceInboxEmailIntake.supports(attachment.name())) {
      return reject(attachment, "unsupported_type");
    }
    int limit = InvoiceInboxEmailIntake.maxAttachmentBytes();
    byte[] bytes;
    try {
      bytes = attachment.read(limit);
    } catch (IOException | MessagingException e) {
      // The whole S3 original is already in memory. Here IO means invalid MIME encoding.
      return reject(attachment, "invalid_attachment_encoding");
    }
    if (bytes.length > limit) {
      return reject(attachment, "attachment_too_large");
    }
    Outcome outcome = InvoiceInboxEmailIntake.accept(
        new DeliveryContext(delivery.clientId(), delivery.orgId(), delivery.userId(),
            config.environment(), delivery.messageId(), attachment.path(), sender),
        attachment.name(), bytes);
    if ("store_failed".equals(outcome.rejectionCode())) {
      throw new IOException("Invoice attachment store unavailable");
    }
    return outcome;
  }

  private static Outcome reject(InboundMimeMessage.Attachment attachment, String reason) {
    return new Outcome(InvoiceInboxEmailIntake.attachmentName(attachment.name()), null, reason);
  }

  private static boolean allowed(String sender, String allowlist) throws JSONException {
    if (allowlist == null) {
      return true;
    }
    JSONArray entries = new JSONArray(allowlist);
    for (int i = 0; i < entries.length(); i++) {
      if (sender.equals(entries.getString(i))) {
        return true;
      }
    }
    return entries.length() == 0;
  }

  private void complete(Delivery delivery, String state, String sender, String results,
      String reason) throws SQLException {
    database.commit(connection -> store.recordOutcome(connection, delivery, state, sender, results,
        reason));
  }
}
