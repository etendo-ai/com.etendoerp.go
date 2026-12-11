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


package com.etendoerp.go.startup;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import javax.annotation.PreDestroy;
import javax.enterprise.context.ApplicationScoped;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.openbravo.client.kernel.ComponentProvider;

import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;

import com.etendoerp.go.inboundmail.InboundMailWorker;
import com.etendoerp.go.inboundmail.InboundMailWorker.Config;

/** Starts the mail worker only on nodes configured with a dedicated queue. */
@ApplicationScoped
@ComponentProvider.Qualifier("com.etendoerp.go.startup.InboundMailStartup")
public class InboundMailStartup extends SessionAwareStartup {
  private static final Logger LOG = LogManager.getLogger(InboundMailStartup.class);
  private static final Duration AWS_TIMEOUT = Duration.ofSeconds(30);
  private ScheduledExecutorService scheduler;
  private SqsClient queue;
  private S3Client originals;
  private boolean stopped;

  @Override
  protected Logger log() {
    return LOG;
  }

  @Override
  protected String name() {
    return "InboundMailStartup";
  }

  @Override
  protected synchronized void runPass() {
    if (stopped || scheduler != null) {
      return;
    }
    Config config = Config.configured();
    if (config == null) {
      return;
    }
    Region region = Region.of(config.region());
    try {
      queue = SqsClient.builder().region(region)
          .httpClientBuilder(ApacheHttpClient.builder().socketTimeout(AWS_TIMEOUT))
          .overrideConfiguration(builder -> builder.apiCallTimeout(AWS_TIMEOUT)).build();
      originals = S3Client.builder().region(region)
          .httpClientBuilder(ApacheHttpClient.builder().socketTimeout(AWS_TIMEOUT))
          .overrideConfiguration(builder -> builder.apiCallTimeout(AWS_TIMEOUT)).build();
      InboundMailWorker worker = new InboundMailWorker(config, queue, originals);
      scheduler = Executors.newSingleThreadScheduledExecutor(job -> {
        Thread thread = new Thread(job, "InboundMailWorker");
        thread.setDaemon(true);
        return thread;
      });
      scheduler.scheduleWithFixedDelay(worker::tick, 0, 2, TimeUnit.SECONDS);
    } catch (RuntimeException e) {
      shutdown();
      throw e;
    }
  }

  @PreDestroy
  synchronized void shutdown() {
    stopped = true;
    if (scheduler != null) {
      scheduler.shutdownNow();
      scheduler = null;
    }
    if (queue != null) {
      queue.close();
      queue = null;
    }
    if (originals != null) {
      originals.close();
      originals = null;
    }
  }
}
