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
 * All portions are Copyright © 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.openbravo.module.remittance.Remittance;

import com.etendoerp.go.schemaforge.telemetry.NeoInternalTenant;
import com.etendoerp.go.schemaforge.telemetry.NeoRoleGroups;
import com.etendoerp.go.schemaforge.telemetry.NeoTelemetryEvents;
import com.etendoerp.go.schemaforge.telemetry.NeoTelemetryIdentity;
import com.etendoerp.go.schemaforge.telemetry.NeoTelemetryService;

/**
 * ETP-6247 — {@code backend_remittance_file_generated}: a remittance's SEPA file was downloaded
 * («Descargar fichero», {@code downloadFile}). The file is generated on every download and never
 * stored, so the event counts downloads; «Confirmar» only checks the file and emits nothing.
 *
 * <p><b>Properties.</b> {@code account_id} (the tenant, {@code AD_Client_ID}), {@code direction}
 * ({@code AR} collection, {@code AP} payment), {@code invoice_count} (distinct invoices of the
 * remittance), {@code channel} ({@code ui} or {@code mcp}),
 * {@code flag_enabled} (always {@code true}: only reached with {@code sepa-remittances} on),
 * {@code scheme} (the SEPA scheme of the file: {@code CORE} or {@code B2B} for a collection, from
 * {@code REM_REMITTANCE.DD_SCHEME} via {@link RemittanceSepaOptions#scheme}; {@code SCT} for a
 * payment; omitted when it cannot be read), {@code role_groups} (the SPA's role segmentation,
 * {@link NeoRoleGroups}) and {@code internal} ({@link NeoInternalTenant}: the tenant owner is on an
 * internal e-mail domain; read on the sender thread, which opens its own pool connection, cached
 * per tenant, {@code false} when it cannot be read — as the other KPI events). No record id, amount
 * or name ever leaves this class; {@link NeoTelemetryService} drops any key it does not allow.
 *
 * <p><b>Identity.</b> The sender thread has no session, so the user, client and account the
 * event belongs to ({@code ad_user_id}, {@code ad_client_id}, {@code etgo_account_id},
 * {@code tenant_type}) are captured with {@link NeoTelemetryService#captureIdentity} on the
 * request thread, before anything is deferred, and handed to the sender with
 * {@link NeoTelemetryIdentity#runWith} (ETP-6228) — the pattern of
 * {@link BankBounceKpiTelemetry}. Without it the event would carry no {@code ad_user_id}, and the
 * remittance KPI counts distinct users.
 *
 * <p><b>Best effort, once the action succeeds.</b> The properties and the identity are read on
 * the request thread and the event is sent right after the action has succeeded, but BEFORE the
 * request's own commit, so a commit that failed afterwards would still have emitted it.
 * {@code downloadFile} is refused inside a batch ({@code ETGO_RemittanceFileDownloadInBatch}), so
 * the send is never deferred to a batch commit; it still goes through
 * {@link NeoBatchScope#runAfterCommit}, which outside a batch runs it at once. It is sent on one
 * bounded background thread and never throws into the action.
 */
final class RemittanceFileTelemetry {

  private static final Logger log = LogManager.getLogger(RemittanceFileTelemetry.class);

  static final String PROP_ACCOUNT_ID = "account_id";
  static final String PROP_DIRECTION = "direction";
  static final String PROP_INVOICE_COUNT = "invoice_count";
  static final String PROP_CHANNEL = "channel";
  static final String PROP_FLAG_ENABLED = "flag_enabled";
  static final String PROP_ROLE_GROUPS = "role_groups";
  static final String PROP_SCHEME = "scheme";
  static final String PROP_INTERNAL = "internal";
  static final String SCHEME_SCT = "SCT";
  static final String DIRECTION_AR = "AR";
  static final String DIRECTION_AP = "AP";

  private static final int QUEUE_CAPACITY = 1000;
  private static final ThreadPoolExecutor SENDER = buildSender();
  private static final AtomicReference<NeoTelemetryService> TELEMETRY_SERVICE =
      new AtomicReference<>();

  private RemittanceFileTelemetry() {
  }

  /**
   * Schedules the event for a downloaded file. Never throws.
   *
   * @param remittance   the remittance
   * @param collection   whether it collects (CORE) rather than pays (SCT)
   * @param invoiceCount its distinct invoices
   */
  static void fileDownloaded(Remittance remittance, boolean collection, int invoiceCount) {
    try {
      Map<String, Object> properties = properties(
          remittance.getClient() != null ? remittance.getClient().getId() : null, collection,
          invoiceCount, BankBounceKpiTelemetry.channel(), NeoRoleGroups.current(),
          schemeOf(remittance, collection));
      String clientId = (String) properties.get(PROP_ACCOUNT_ID);
      NeoTelemetryService service = telemetry();
      // ETP-6228: the sender thread has no session, so the identity is captured here, on the
      // request thread, before the send can be deferred.
      NeoTelemetryIdentity identity = service.captureIdentity(clientId, null);
      NeoBatchScope.runAfterCommit(() -> send(service, identity, properties, clientId));
    } catch (RuntimeException e) {
      log.debug("Remittance file telemetry skipped: {}", e.getMessage());
    }
  }

  /**
   * The event's properties.
   *
   * @param accountId    the tenant
   * @param collection   collection (AR) or payment (AP)
   * @param invoiceCount distinct invoices
   * @param channel      {@code ui} or {@code mcp}
   * @param roleGroups   the role groups; omitted when empty
   * @param scheme       {@code CORE}, {@code B2B} or {@code SCT}; omitted when {@code null}
   * @return the properties, in a stable order
   */
  static Map<String, Object> properties(String accountId, boolean collection, int invoiceCount,
      String channel, List<String> roleGroups, String scheme) {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put(PROP_ACCOUNT_ID, accountId);
    properties.put(PROP_DIRECTION, collection ? DIRECTION_AR : DIRECTION_AP);
    properties.put(PROP_INVOICE_COUNT, invoiceCount);
    properties.put(PROP_CHANNEL, channel);
    properties.put(PROP_FLAG_ENABLED, true);
    if (roleGroups != null && !roleGroups.isEmpty()) {
      properties.put(PROP_ROLE_GROUPS, roleGroups);
    }
    if (scheme != null) {
      properties.put(PROP_SCHEME, scheme);
    }
    return properties;
  }

  /** {@code SCT} for a payment, the remittance's CORE/B2B scheme for a collection, else null. */
  private static String schemeOf(Remittance remittance, boolean collection) {
    if (!collection) {
      return SCHEME_SCT;
    }
    try {
      return RemittanceSepaOptions.scheme(remittance);
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static void send(NeoTelemetryService service, NeoTelemetryIdentity identity,
      Map<String, Object> properties, String clientId) {
    try {
      SENDER.execute(() -> {
        try {
          properties.put(PROP_INTERNAL, NeoInternalTenant.isInternal(clientId));
          NeoTelemetryIdentity.runWith(identity,
              () -> service.emit(NeoTelemetryEvents.BACKEND_REMITTANCE_FILE_GENERATED, properties,
                  clientId));
        } catch (RuntimeException e) {
          log.debug("Remittance file telemetry: emit failed: {}", e.getMessage());
        }
      });
    } catch (RejectedExecutionException e) {
      log.debug("Remittance file telemetry queue full; dropping the event");
    }
  }

  /**
   * Package-private seam for tests; pass {@code null} to restore the runtime service.
   *
   * @param service the service events are emitted through, or {@code null}
   */
  static void setTelemetryService(NeoTelemetryService service) {
    TELEMETRY_SERVICE.set(service);
  }

  private static NeoTelemetryService telemetry() {
    NeoTelemetryService local = TELEMETRY_SERVICE.get();
    if (local == null) {
      synchronized (RemittanceFileTelemetry.class) {
        local = TELEMETRY_SERVICE.get();
        if (local == null) {
          local = NeoTelemetryService.runtime();
          TELEMETRY_SERVICE.set(local);
        }
      }
    }
    return local;
  }

  private static ThreadPoolExecutor buildSender() {
    ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(QUEUE_CAPACITY), runnable -> {
          Thread thread = new Thread(runnable, "remittance-file-telemetry");
          thread.setDaemon(true);
          return thread;
        });
    executor.allowCoreThreadTimeOut(true);
    return executor;
  }
}
