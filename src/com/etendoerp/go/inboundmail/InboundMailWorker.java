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

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;

import com.etendoerp.go.common.GoRuntimeProperties;

/** Polls the dedicated, raw-delivery SNS subscription and inventories its private S3 prefix. */
public final class InboundMailWorker {
  private static final Logger LOG = LogManager.getLogger(InboundMailWorker.class);
  private static final Duration INVENTORY_INTERVAL = Duration.ofMinutes(1);
  private static final Duration NOTIFICATION_GRACE = Duration.ofMinutes(10);

  /** One queue and one object prefix are bound to each configured deployment. */
  public record Config(String environment, String queueUrl, String bucket, String prefix,
                       String region) {
    /** Validates the endpoint and storage scope before the worker starts. */
    public Config {
      if (environment.isBlank() || environment.length() > 128 || queueUrl.isBlank()
          || bucket.isBlank() || !prefix.endsWith("/") || prefix.length() > 896
          || region.isBlank()) {
        throw new IllegalArgumentException("Incomplete inbound mail configuration");
      }
    }

    /**
     * Reads the worker configuration from runtime settings.
     *
     * @return configured worker scope, or null when the queue is not configured
     */
    public static Config configured() {
      String queue = setting("queue.url", "QUEUE_URL");
      return queue.isBlank() ? null : new Config(setting("environment", "ENVIRONMENT"), queue,
          setting("bucket", "BUCKET"), setting("prefix", "PREFIX"), setting("region", "REGION"));
    }

    private static String setting(String property, String suffix) {
      return GoRuntimeProperties.readValue("etendo.go.inbound.mail." + property,
          "ETGO_INBOUND_MAIL_" + suffix, "").trim();
    }
  }

  @FunctionalInterface
  interface DatabaseWrite {
    /**
     * Writes the current batch using the transaction's connection.
     *
     * @param connection active transaction connection
     * @throws SQLException if the write fails
     */
    void run(Connection connection) throws SQLException;
  }

  @FunctionalInterface
  interface Database {
    /**
     * Runs the write and commits before returning.
     *
     * @param write database work to apply
     * @throws SQLException if the transaction cannot be completed
     */
    void commit(DatabaseWrite write) throws SQLException;
  }

  private final Config config;
  private final SqsClient queue;
  private final S3Client originals;
  private final Clock clock;
  private final Database database;
  private final InboundMailStore store = new InboundMailStore();
  private final InvoiceMailConsumer invoiceConsumer;
  private String inventoryCursor;
  private Instant nextInventory = Instant.EPOCH;

  /**
   * Creates the worker with the application database and system clock.
   *
   * @param config deployment scope
   * @param queue client used for the dedicated notification queue
   * @param originals client used for the private originals bucket
   */
  public InboundMailWorker(Config config, SqsClient queue, S3Client originals) {
    this(config, queue, originals, Clock.systemUTC(), InboundMailWorker::commit);
  }

  InboundMailWorker(Config config, SqsClient queue, S3Client originals, Clock clock,
      Database database) {
    this.config = Objects.requireNonNull(config);
    this.queue = Objects.requireNonNull(queue);
    this.originals = Objects.requireNonNull(originals);
    this.clock = Objects.requireNonNull(clock);
    this.database = Objects.requireNonNull(database);
    this.invoiceConsumer = new InvoiceMailConsumer(config, originals, database);
  }

  /** Runs serially on the application scheduler. AWS and database failures retry independently. */
  public void tick() {
    invoiceConsumer.tick();
    try {
      poll();
    } catch (RuntimeException e) {
      LOG.warn("Inbound mail queue poll failed ({})", e.getClass().getSimpleName());
    }
    if (!clock.instant().isBefore(nextInventory)) {
      nextInventory = clock.instant().plus(INVENTORY_INTERVAL);
      try {
        reconcilePage();
      } catch (SQLException | RuntimeException e) {
        LOG.warn("Inbound mail inventory failed ({})", e.getClass().getSimpleName());
      }
    }
  }

  void poll() {
    for (Message message : queue.receiveMessage(ReceiveMessageRequest.builder().queueUrl(config.queueUrl())
        .maxNumberOfMessages(1).waitTimeSeconds(10).build()).messages()) {
      try {
        SesReceipt receipt = SesReceipt.parse(message.body(), config.bucket(), config.prefix());
        database.commit(connection -> store.register(connection, config.environment(), receipt));
        queue.deleteMessage(DeleteMessageRequest.builder().queueUrl(config.queueUrl())
            .receiptHandle(message.receiptHandle()).build());
      } catch (JSONException | SQLException | RuntimeException e) {
        // Keep failed messages visible to SQS redrive. Never include bodies or receipt handles.
        LOG.warn("Inbound mail notification left for redrive ({})", e.getClass().getSimpleName());
      }
    }
  }

  void reconcilePage() throws SQLException {
    Instant cutoff = clock.instant().minus(NOTIFICATION_GRACE);
    ListObjectsV2Request.Builder request = ListObjectsV2Request.builder().bucket(config.bucket())
        .prefix(config.prefix()).maxKeys(100);
    if (inventoryCursor != null) {
      request.startAfter(inventoryCursor);
    }
    ListObjectsV2Response page = originals.listObjectsV2(request.build());
    database.commit(connection -> {
      for (S3Object object : page.contents()) {
        String key = object.key();
        if (key.startsWith(config.prefix()) && object.lastModified().isBefore(cutoff)) {
          String messageId = key.substring(config.prefix().length());
          if (SesReceipt.isMessageId(messageId)) {
            store.registerMissingNotification(connection, config.environment(), messageId, key);
          }
        }
      }
    });
    inventoryCursor = Boolean.TRUE.equals(page.isTruncated()) && !page.contents().isEmpty()
        ? page.contents().get(page.contents().size() - 1).key() : null;
  }

  private static void commit(DatabaseWrite write) throws SQLException {
    try {
      OBContext.setOBContext("0", "0", "0", "0");
      write.run(OBDal.getInstance().getConnection(false));
      OBDal.getInstance().commitAndClose();
    } catch (SQLException | RuntimeException e) {
      OBDal.getInstance().rollbackAndClose();
      throw e;
    } finally {
      OBContext.setOBContext((OBContext) null);
    }
  }
}
