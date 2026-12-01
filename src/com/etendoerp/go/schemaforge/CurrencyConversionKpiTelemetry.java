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

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.erpCommon.utility.OBCurrencyUtils;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.DocumentType;

import com.etendoerp.go.schemaforge.handlers.ConversionRateHandler;
import com.etendoerp.go.schemaforge.telemetry.NeoInternalTenant;
import com.etendoerp.go.schemaforge.telemetry.NeoRoleGroups;
import com.etendoerp.go.schemaforge.telemetry.NeoTelemetryEvents;
import com.etendoerp.go.schemaforge.telemetry.NeoTelemetryIdentity;
import com.etendoerp.go.schemaforge.telemetry.NeoTelemetryService;

/**
 * ETP-6365 — the Currency Conversion KPI events (issue etendo-ai#202): the share of the manual
 * currencies created in a month that get at least one completed sales or purchase invoice in that
 * currency within 30 days. The collector joins the two events by ({@code account_id},
 * {@code currency}), so both carry the currency as the same string: its ISO code, trimmed and
 * upper-cased ({@link #isoKey}).
 *
 * <ul>
 *   <li>{@code backend_manual_currency_created} — {@link #manualCurrencyCreated}, called by
 *       {@code ConversionRateWriteActions} once a {@code createManualCurrency} ("Nueva divisa")
 *       has written its rates, on every channel. Never for {@code createManualRate},
 *       {@code updateManualRate}, a delete, a preview or a refusal. Properties {@code account_id},
 *       {@code currency}, {@code channel}, {@code flag_enabled} (always {@code true}: the action is
 *       gated by {@code currency-conversion-v2}) and {@code role_groups}.</li>
 *   <li>{@code backend_foreign_currency_invoice_completed} — {@link #invoiceCompleted}, called by
 *       {@code InvoiceCompletionService} after every completion it runs: the header
 *       {@code documentAction} {@code CO} of {@code sales-invoice} / {@code purchase-invoice} and
 *       the create-and-complete flows (order, shipment, quotation, purchase creation, invoice
 *       inbox). One place for every path, so one completion is one event. Emitted only when that
 *       completion moved the invoice into {@code CO} (it was not {@code CO} before, the process
 *       answered below 400 and the stored status is now {@code CO}), the invoice is not a return
 *       or credit note ({@link #isReturn}), its currency differs from its organization's currency
 *       and {@code currency-conversion-v2} is on for the account. Properties {@code account_id},
 *       {@code currency}, {@code invoice_type} ({@code sales|purchase}, from {@code IsSOTrx}),
 *       {@code currency_origin} ({@code auto} when the currency is one the downloader fetches —
 *       the same {@code autoCurrencyIds} the conversion-rates window uses — else
 *       {@code manual}), {@code channel}, {@code flag_enabled} and {@code role_groups}.</li>
 * </ul>
 *
 * <p>Both events also carry {@code internal} ({@link NeoInternalTenant}, read on the sender
 * thread) and the common identity, {@code tenant_type} included.</p>
 *
 * <p><b>Counts only.</b> No amount, document number, record id or name ever leaves this class;
 * {@link NeoTelemetryService} drops any key it does not allow.</p>
 *
 * <p><b>Identity and delivery</b> follow {@link RemittanceFileTelemetry}: the properties and the
 * identity ({@link NeoTelemetryService#captureIdentity}) are read on the request thread, the send
 * goes through {@link NeoBatchScope#runAfterCommit} (inside a batch, after the batch commits;
 * outside, at once — before the request's own commit, best effort) and runs on one bounded
 * background thread (queue 1000, dropped when full). Telemetry never throws into the request, and
 * its reads run under a savepoint so a failed read cannot abort the business transaction.</p>
 */
public final class CurrencyConversionKpiTelemetry {

  private static final Logger log = LogManager.getLogger(CurrencyConversionKpiTelemetry.class);

  static final String PROP_ACCOUNT_ID = "account_id";
  static final String PROP_CURRENCY = "currency";
  static final String PROP_INVOICE_TYPE = "invoice_type";
  static final String PROP_CURRENCY_ORIGIN = "currency_origin";
  static final String PROP_CHANNEL = "channel";
  static final String PROP_FLAG_ENABLED = "flag_enabled";
  static final String PROP_ROLE_GROUPS = "role_groups";
  static final String PROP_INTERNAL = "internal";
  static final String INVOICE_TYPE_SALES = "sales";
  static final String INVOICE_TYPE_PURCHASE = "purchase";
  static final String ORIGIN_AUTO = "auto";
  static final String ORIGIN_MANUAL = "manual";
  static final String STATUS_COMPLETE = "CO";

  private static final String INVOICE_STATE_SQL =
      "SELECT i.docstatus, i.issotrx, i.c_currency_id, c.iso_code, i.ad_org_id, i.ad_client_id,"
          + " COALESCE(NULLIF(i.c_doctype_id, '0'), i.c_doctypetarget_id)"
          + " FROM c_invoice i LEFT JOIN c_currency c ON c.c_currency_id = i.c_currency_id"
          + " WHERE i.c_invoice_id = ?";
  private static final String FLAG_MEMO_KEY =
      CurrencyConversionKpiTelemetry.class.getName() + "|flag|";
  private static final int QUEUE_CAPACITY = 1000;

  private static final ThreadPoolExecutor SENDER = buildSender();
  private static final AtomicReference<NeoTelemetryService> TELEMETRY_SERVICE =
      new AtomicReference<>();
  /** {@code (clientId, orgCurrencyId) -> auto currency ids}; a seam for unit tests. */
  private static final AtomicReference<BiFunction<String, String, Set<String>>> AUTO_CURRENCIES =
      new AtomicReference<>();
  /** The {@code currency-conversion-v2} flag of the request; a seam for unit tests. */
  private static final AtomicReference<BooleanSupplier> FLAG = new AtomicReference<>();

  private CurrencyConversionKpiTelemetry() {
  }

  /** The stored columns the invoice event is decided from. */
  record InvoiceState(String docStatus, boolean sales, String currencyId, String isoCode,
      String orgId, String clientId, String docTypeId) {
  }

  // --- backend_manual_currency_created ---------------------------------------------------------

  /**
   * Schedules {@code backend_manual_currency_created} for a manual currency just created. Never
   * throws.
   *
   * @param accountId the tenant ({@code AD_Client_ID}) the rate was written for
   * @param isoCode   the ISO code of the new currency
   */
  public static void manualCurrencyCreated(String accountId, String isoCode) {
    try {
      String currency = isoKey(isoCode);
      if (currency == null) {
        return;
      }
      Map<String, Object> properties = manualCurrencyProperties(accountId, currency,
          BankBounceKpiTelemetry.channel(), NeoRoleGroups.current());
      schedule(NeoTelemetryEvents.BACKEND_MANUAL_CURRENCY_CREATED, properties, accountId);
    } catch (RuntimeException e) {
      log.debug("Manual currency telemetry skipped: {}", e.getMessage());
    }
  }

  static Map<String, Object> manualCurrencyProperties(String accountId, String currency,
      String channel, List<String> roleGroups) {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put(PROP_ACCOUNT_ID, accountId);
    properties.put(PROP_CURRENCY, currency);
    properties.put(PROP_CHANNEL, channel);
    properties.put(PROP_FLAG_ENABLED, true);
    putRoleGroups(properties, roleGroups);
    return properties;
  }

  // --- backend_foreign_currency_invoice_completed ---------------------------------------------

  /**
   * The stored status of the invoice right before {@code InvoiceCompletionService} runs the
   * completion process ({@code ""} when null), or {@code null} when it cannot be read — then no
   * event is sent for this completion. Never throws.
   *
   * @param invoiceId the invoice about to be completed
   * @return the status before, or {@code null}
   */
  static String statusBeforeCompletion(String invoiceId) {
    try {
      InvoiceState before = queryState(invoiceId);
      if (before == null) {
        return null;
      }
      return before.docStatus() == null ? "" : before.docStatus();
    } catch (Exception e) {
      log.debug("Foreign currency invoice telemetry: no status snapshot: {}", e.getMessage());
      return null;
    }
  }

  /**
   * Called once by {@code InvoiceCompletionService} after the completion process answered: when
   * that completion moved a non-return invoice in a foreign currency into {@code CO} with the flag
   * on, schedules {@code backend_foreign_currency_invoice_completed}. Never throws.
   *
   * @param invoiceId    the invoice
   * @param statusBefore what {@link #statusBeforeCompletion} answered
   * @param response     the completion's answer
   */
  static void invoiceCompleted(String invoiceId, String statusBefore, NeoResponse response) {
    try {
      if (statusBefore == null || STATUS_COMPLETE.equals(statusBefore) || response == null
          || response.getHttpStatus() >= 400) {
        return;
      }
      InvoiceState now = queryState(invoiceId);
      if (now == null || !STATUS_COMPLETE.equals(now.docStatus())) {
        return;
      }
      String orgCurrencyId = orgCurrencyId(now.orgId(), now.clientId());
      String currency = isoKey(now.isoCode());
      if (currency == null || orgCurrencyId == null || orgCurrencyId.equals(now.currencyId())
          || isReturn(now) || !flagEnabled(now.clientId())) {
        return;
      }
      boolean auto = autoCurrencyIds(now.clientId(), orgCurrencyId).contains(now.currencyId());
      Map<String, Object> properties = invoiceProperties(now.clientId(), currency, now.sales(),
          auto, BankBounceKpiTelemetry.channel(), NeoRoleGroups.current());
      schedule(NeoTelemetryEvents.BACKEND_FOREIGN_CURRENCY_INVOICE_COMPLETED, properties,
          now.clientId());
    } catch (Exception e) {
      log.debug("Foreign currency invoice telemetry skipped: {}", e.getMessage());
    }
  }

  /**
   * Whether the invoice is a return or a credit note: its document type is a rectificative one by
   * the rule behind {@code arInvoiceSubtype} / {@code apInvoiceSubtype}
   * ({@link SalesInvoiceHeaderHandler#isRectificativeDocType},
   * {@link PurchaseInvoiceHeaderHandler#isRectificativeDocType}), or a corrective one
   * ({@link RectificativeSupport#isCorrective}: {@code IsReturn} or rectificative). An unknown type
   * is not a return.
   */
  private static boolean isReturn(InvoiceState state) {
    if (state.docTypeId() == null) {
      return false;
    }
    OBContext.setAdminMode(true);
    try {
      DocumentType docType = OBDal.getInstance().get(DocumentType.class, state.docTypeId());
      boolean rectificative = state.sales()
          ? SalesInvoiceHeaderHandler.isRectificativeDocType(docType)
          : PurchaseInvoiceHeaderHandler.isRectificativeDocType(docType);
      return rectificative || RectificativeSupport.isCorrective(docType);
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  static Map<String, Object> invoiceProperties(String accountId, String currency, boolean sales,
      boolean auto, String channel, List<String> roleGroups) {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put(PROP_ACCOUNT_ID, accountId);
    properties.put(PROP_CURRENCY, currency);
    properties.put(PROP_INVOICE_TYPE, sales ? INVOICE_TYPE_SALES : INVOICE_TYPE_PURCHASE);
    properties.put(PROP_CURRENCY_ORIGIN, auto ? ORIGIN_AUTO : ORIGIN_MANUAL);
    properties.put(PROP_CHANNEL, channel);
    properties.put(PROP_FLAG_ENABLED, true);
    putRoleGroups(properties, roleGroups);
    return properties;
  }

  /** The invoice organization's currency, else the client's; {@code null} when neither has one. */
  private static String orgCurrencyId(String orgId, String clientId) {
    String currencyId = orgId == null ? null : OBCurrencyUtils.getOrgCurrency(orgId);
    if (StringUtils.isBlank(currencyId) && clientId != null) {
      Client client = OBDal.getInstance().get(Client.class, clientId);
      if (client != null && client.getCurrency() != null) {
        currencyId = client.getCurrency().getId();
      }
    }
    return StringUtils.trimToNull(currencyId);
  }

  /** {@code currency-conversion-v2} for the request's account, once per batch; failure is off. */
  private static boolean flagEnabled(String clientId) {
    try {
      BooleanSupplier flag = FLAG.get();
      if (flag != null) {
        return flag.getAsBoolean();
      }
      return Boolean.TRUE.equals(NeoBatchScope.memoize(FLAG_MEMO_KEY + clientId,
          CurrencyConversionV2Flag::isEnabled));
    } catch (RuntimeException e) {
      return false;
    }
  }

  private static Set<String> autoCurrencyIds(String clientId, String orgCurrencyId) {
    BiFunction<String, String, Set<String>> local = AUTO_CURRENCIES.get();
    if (local != null) {
      return local.apply(clientId, orgCurrencyId);
    }
    Connection conn = OBDal.getInstance().getConnection(true);
    return underSavepoint(conn, () -> ConversionRateHandler.autoCurrencyIds(clientId,
        orgCurrencyId));
  }

  static InvoiceState queryState(String invoiceId) throws SQLException {
    if (StringUtils.isBlank(invoiceId)) {
      return null;
    }
    Connection conn = OBDal.getInstance().getConnection();
    Savepoint savepoint = conn.setSavepoint();
    try {
      InvoiceState state = readState(conn, invoiceId);
      conn.releaseSavepoint(savepoint);
      return state;
    } catch (SQLException | RuntimeException e) {
      rollbackQuietly(conn, savepoint);
      throw e;
    }
  }

  private static InvoiceState readState(Connection conn, String invoiceId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(INVOICE_STATE_SQL)) {
      ps.setString(1, invoiceId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new InvoiceState(rs.getString(1), "Y".equals(rs.getString(2)), rs.getString(3),
            rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7));
      }
    }
  }

  private static <T> T underSavepoint(Connection conn, Supplier<T> read) {
    Savepoint savepoint;
    try {
      savepoint = conn.setSavepoint();
    } catch (SQLException e) {
      throw new IllegalStateException("Could not open a savepoint", e);
    }
    try {
      T result = read.get();
      conn.releaseSavepoint(savepoint);
      return result;
    } catch (SQLException e) {
      rollbackQuietly(conn, savepoint);
      throw new IllegalStateException("Could not release the savepoint", e);
    } catch (RuntimeException e) {
      rollbackQuietly(conn, savepoint);
      throw e;
    }
  }

  private static void rollbackQuietly(Connection conn, Savepoint savepoint) {
    try {
      conn.rollback(savepoint);
    } catch (SQLException rollbackFailure) {
      log.debug("Currency conversion telemetry: savepoint rollback failed: {}",
          rollbackFailure.getMessage());
    }
  }

  // --- shared ----------------------------------------------------------------------------------

  /**
   * The join key of both events: the ISO code trimmed and upper-cased, {@code null} when blank.
   *
   * @param isoCode the stored ISO code
   * @return the key
   */
  static String isoKey(String isoCode) {
    String trimmed = StringUtils.trimToNull(isoCode);
    return trimmed == null ? null : trimmed.toUpperCase(Locale.ROOT);
  }

  private static void putRoleGroups(Map<String, Object> properties, List<String> roleGroups) {
    if (roleGroups != null && !roleGroups.isEmpty()) {
      properties.put(PROP_ROLE_GROUPS, roleGroups);
    }
  }

  private static void schedule(String event, Map<String, Object> properties, String clientId) {
    NeoTelemetryService service = telemetry();
    NeoTelemetryIdentity identity = service.captureIdentity(clientId, null);
    NeoBatchScope.runAfterCommit(() -> send(service, identity, event, properties, clientId));
  }

  private static void send(NeoTelemetryService service, NeoTelemetryIdentity identity,
      String event, Map<String, Object> properties, String clientId) {
    try {
      SENDER.execute(() -> {
        try {
          properties.put(PROP_INTERNAL, NeoInternalTenant.isInternal(clientId));
          NeoTelemetryIdentity.runWith(identity, () -> service.emit(event, properties, clientId));
        } catch (RuntimeException e) {
          log.debug("Currency conversion telemetry: emit failed: {}", e.getMessage());
        }
      });
    } catch (RejectedExecutionException e) {
      log.debug("Currency conversion telemetry queue full; dropping the event");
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

  /**
   * Package-private seam for tests; pass {@code null} to restore the runtime reads.
   *
   * @param autoCurrencies {@code (clientId, orgCurrencyId) -> auto currency ids}, or {@code null}
   * @param flag           the flag answer, or {@code null}
   */
  static void setSeams(BiFunction<String, String, Set<String>> autoCurrencies,
      BooleanSupplier flag) {
    AUTO_CURRENCIES.set(autoCurrencies);
    FLAG.set(flag);
  }

  private static NeoTelemetryService telemetry() {
    NeoTelemetryService local = TELEMETRY_SERVICE.get();
    if (local == null) {
      synchronized (CurrencyConversionKpiTelemetry.class) {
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
          Thread thread = new Thread(runnable, "currency-conversion-kpi-telemetry");
          thread.setDaemon(true);
          return thread;
        });
    executor.allowCoreThreadTimeOut(true);
    return executor;
  }
}
