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

import java.util.Collections;
import java.util.Date;
import java.util.Set;

import javax.servlet.http.HttpServletResponse;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.module.sii.data.AEATSIIConfig;
import org.openbravo.module.sii.utils.SIIUtils;

import com.etendoerp.go.schemaforge.util.NeoActionContract;

/**
 * ETP-6284 — the "Importación con DUA" check of a purchase invoice ({@code C_Invoice.EM_Etgo_Import_Dua},
 * owned by com.etendoerp.go) and the header rule it brings.
 *
 * <p>The check marks the invoice as an import with DUA <b>independently of SII</b>: an organization
 * that imports but does not file SII from Etendo still records the DUA, its date and the manual
 * import tax lines. The SII invoice type F5 / LC only says how SII reports it; for an organization
 * adopted to SII the SPA sets F5 when the check is on.
 *
 * <p>An SII invoice type F5 / LC counts as checked ({@link #isImportDua}), so a legacy or Classic
 * import without the check follows the same rules. Header rule ({@link #checkHeaderWrite}): on an
 * import and with Múltiple DUA off, the invoice needs DUA and Fecha DUA — the rule Classic
 * ({@code FacturasEventHandler.checkDUAFields}) applies to F5 / LC only. That requirement holds
 * only when the organization files SII for the invoice ({@link #orgFilesSii}); for any other
 * organization DUA and Fecha DUA stay optional. Everything else of the feature is independent of
 * SII. Turning the check on while the {@code sii-import-dua} flag is off is refused with
 * {@link SiiImportDuaFlag#featureDisabled()}. Called explicitly by
 * {@link PurchaseInvoiceHeaderHandler}, so it holds on REST single, batch and MCP alike.
 *
 * <p>SII invoice type F5 (QA CP-21b, {@link #applyImportInvoiceType} and
 * {@link #alignInvoiceTypeBeforeCompletion}): on a draft whose organization files SII, an import
 * with the check on and a type other than F5 / LC is written as F5 — the backend form of the SIF
 * tab's {@code importDuaInvoiceTypeToSet} (SPA {@code importDua.js}), which the MCP and API paths
 * never ran, so they completed with the generic F1 (or none) and SII refused it. LC stays a valid
 * explicit choice. Turning the stored check off on such a draft writes F1 back
 * ({@link #revertTypeOnUncheck}) unless the caller sends a type itself — the backend form of the
 * SPA's {@code importDuaUncheckPatch} — so an unchecked invoice is no longer read as an import.
 */
final class PurchaseInvoiceImportDua {

  /** DAL property of {@code EM_Etgo_Import_Dua} (read by name: no generated getter needed). */
  static final String FIELD_IMPORT_DUA = "etgoImportDua";
  static final String FIELD_MULTI_DUA = Invoice.PROPERTY_AEATSIIMULTIDUA;
  static final String FIELD_DUA = Invoice.PROPERTY_AEATSIIDUA;
  static final String FIELD_DUA_DATE = Invoice.PROPERTY_AEATSIIFECHADUA;
  static final String FIELD_SII_TYPE = Invoice.PROPERTY_AEATSIICLAVETIPOFC;
  static final String FIELD_ORG = Invoice.PROPERTY_ORGANIZATION;
  static final String FIELD_ACCOUNTING_DATE = Invoice.PROPERTY_ACCOUNTINGDATE;
  static final String FIELD_INVOICE_DATE = Invoice.PROPERTY_INVOICEDATE;

  static final String MSG_DUA_REQUIRED = "ETGO_PurchaseInvoiceImportDuaRequired";

  /** Hints-catalog keys (neo_hints_{es,en}.properties, no AD_MESSAGE). */
  static final String MSG_NO_IMPORT_TAX = "purchaseInvoiceImportWithoutTaxes";
  static final String MSG_NO_IMPORT_TAX_HINT = "purchaseInvoiceImportWithoutTaxesHint";
  static final String MSG_NOT_IN_ONE_STEP = "purchaseInvoiceImportNotInOneStep";

  private static final int HTTP_UNPROCESSABLE = 422;

  /** The DocAction values {@code C_Invoice_Post} completes a draft with: Complete and Approve. */
  private static final Set<String> COMPLETING_ACTIONS = Set.of("CO", "AP");

  /** The SII invoice type an import with DUA gets when it has another one (the SIF tab's). */
  static final String DEFAULT_IMPORT_TYPE = "F5";

  /** The SII invoice type an unchecked import goes back to (SPA {@code IMPORT_DUA_UNCHECK_TYPE}). */
  static final String UNCHECK_TYPE = "F1";

  private static final Logger log = LogManager.getLogger(PurchaseInvoiceImportDua.class);

  private PurchaseInvoiceImportDua() {
  }

  /**
   * Whether the stored invoice is an import with DUA: the "Importación con DUA" check on, or an SII
   * invoice type F5 / LC (a legacy or Classic invoice without the check counts as checked).
   */
  static boolean isImportDua(Invoice invoice) {
    if (invoice == null) {
      return false;
    }
    return storedCheck(invoice) || isImportKey(invoice.getAeatsiiClaveTipoFc());
  }

  /** The stored check alone. */
  private static boolean storedCheck(Invoice invoice) {
    try {
      return isYes(invoice.get(FIELD_IMPORT_DUA));
    } catch (RuntimeException e) {
      // The column is not in the runtime model yet (update.database pending): treat as off.
      log.debug("[ETP-6284] Import DUA check not readable on invoice {}: {}", invoice.getId(),
          e.getMessage());
      return false;
    }
  }

  static boolean isImportKey(Object key) {
    return "F5".equals(key) || "LC".equals(key);
  }

  /**
   * Refuses a header create / update that would leave the check on without DUA and Fecha DUA
   * (Múltiple DUA off) on an invoice whose organization files SII, or that turns the check on while
   * the feature is off. {@code null} lets the write go on.
   *
   * @param context the header request
   * @return the refusal, or {@code null}
   */
  static NeoResponse checkHeaderWrite(NeoContext context) {
    if (context == null || !NeoEndpointType.CRUD.equals(context.getEndpointType())) {
      return null;
    }
    String method = context.getHttpMethod();
    boolean create = "POST".equals(method);
    if (!create && !"PUT".equals(method) && !"PATCH".equals(method)) {
      return null;
    }
    JSONObject body = PurchaseInvoiceTaxExtension.dataNode(context.getRequestBody());
    Invoice stored = create ? null : readInvoice(context.getRecordId());
    if (!create && stored == null) {
      return null; // unknown or invisible: the default CRUD path answers it
    }
    if (turnsCheckOn(body, stored) && !SiiImportDuaFlag.isEnabled()) {
      return SiiImportDuaFlag.featureDisabled();
    }
    HeaderState state = HeaderState.of(body, stored);
    // The SII lookup runs only when the DUA is actually missing.
    return state.missesDua() && orgFilesSii(orgIdOf(body, stored), accountingDateOf(body, stored))
        ? NeoMessageText.error(HttpServletResponse.SC_BAD_REQUEST, MSG_DUA_REQUIRED)
        : null;
  }

  /**
   * Refuses to complete ({@code documentAction} CO) an import with DUA that has no import tax line,
   * i.e. no active manual {@code C_InvoiceTax} row ({@link PurchaseInvoiceManualTaxLines}) — the
   * rows the SPA lists and counts under "Impuestos de importación". Neither SII nor Múltiple DUA
   * matters. With the feature flag off nothing is refused: the user could not add the line.
   *
   * <p>Judged on the <b>stored</b> invoice, not on the request body: a completion answers from the
   * pre-hook, so header fields sent next to {@code documentAction} are never saved. Call it before
   * any pre-completion write.
   *
   * @param context the header request
   * @return the 422 refusal, or {@code null}
   */
  static NeoResponse checkCompletion(NeoContext context) {
    if (context == null || !completes(context)) {
      return null;
    }
    Invoice stored = readInvoice(context.getRecordId());
    // An invoice already completed keeps the core's own answer to a second completion.
    if (!isImportDua(stored) || Boolean.TRUE.equals(stored.isProcessed())
        || !SiiImportDuaFlag.isEnabled()
        || !PurchaseInvoiceManualTaxLines.lacksManualTaxLines(context.getRecordId())) {
      return null;
    }
    NeoResponse refusal = NeoMessageText.error(HTTP_UNPROCESSABLE, MSG_NO_IMPORT_TAX);
    try {
      refusal.getBody().getJSONObject("error").put(NeoCrudHandler.KEY_HINT,
          NeoMessageText.text(MSG_NO_IMPORT_TAX_HINT));
    } catch (JSONException e) {
      log.debug("[ETP-6284] Could not attach the hint: {}", e.getMessage());
    }
    return refusal;
  }

  /**
   * Refuses an import with DUA (SII type F5 / LC in {@code sifFields}) in the actions that create
   * AND complete a purchase invoice in one call: such an invoice has no DUA nor import tax lines
   * yet, and {@link #checkCompletion} never sees it. Called before anything is created, by the
   * purchase order / goods receipt and by the vendor return.
   *
   * @param body the action's request body, may be {@code null}
   * @return the 422, or {@code null} when the creation may go on
   */
  static NeoResponse checkOneStepCreation(JSONObject body) {
    JSONObject sifFields = body == null ? null
        : NeoActionContract.asObject(body.opt(InvoiceSifPreset.PARAM_SIF_FIELDS));
    if (sifFields == null || !isImportKey(sifFields.optString(FIELD_SII_TYPE))) {
      return null;
    }
    return NeoMessageText.error(HTTP_UNPROCESSABLE, MSG_NOT_IN_ONE_STEP);
  }

  /**
   * Whether the request ends up completing the invoice: the forms the header completes itself
   * ({@link InvoiceCalloutHelper#isInvoiceCompleteAction}), or the DocAction button, under its
   * field or its column name, when the action that will really run
   * ({@link DocActionRequestSupport#effectiveDocAction}: a call without {@code docAction} runs the
   * stored one) is one of {@link #COMPLETING_ACTIONS}. An action that cannot be resolved reads as
   * not completing, as in {@link DocumentRateGuards}. A PUT/PATCH with {@code AP} only saves the
   * value, so it is not a completion.
   */
  private static boolean completes(NeoContext context) {
    if (InvoiceCalloutHelper.isInvoiceCompleteAction(context)) {
      return true;
    }
    if (!DocActionRequestSupport.isDocActionButtonPost(context)) {
      return false;
    }
    try {
      String action = DocActionRequestSupport.effectiveDocAction(context);
      return action != null && COMPLETING_ACTIONS.contains(action);
    } catch (RuntimeException e) {
      log.debug("[ETP-6284] Could not resolve the DocAction of {}: {}", context.getRecordId(),
          e.getMessage());
      return false;
    }
  }

  /**
   * Sets the SII invoice type of a header create / update to F5 when, once the write is applied,
   * the invoice is an import with the check on, its type is not F5 / LC, it is a draft not sent to
   * SII, and its organization files SII for it. The MCP / API counterpart of the SIF tab writing
   * F5 as a pending edit (QA CP-21b). Never throws: the write goes on unchanged on any failure.
   *
   * @param context the header request
   */
  static void applyImportInvoiceType(NeoContext context) {
    if (context == null || !NeoEndpointType.CRUD.equals(context.getEndpointType())) {
      return;
    }
    String method = context.getHttpMethod();
    boolean create = "POST".equals(method);
    if (!create && !"PUT".equals(method) && !"PATCH".equals(method)) {
      return;
    }
    JSONObject body = PurchaseInvoiceTaxExtension.dataNode(context.getRequestBody());
    if (body == null) {
      return;
    }
    Invoice stored = create ? null : readInvoice(context.getRecordId());
    if (!create && (stored == null || PurchaseInvoiceTaxExtension.isLocked(stored))) {
      return;
    }
    if (!create) {
      revertTypeOnUncheck(context, body, stored);
    }
    if (!SiiImportDuaFlag.isEnabled()) {
      return;
    }
    boolean check = HeaderState.flag(body, FIELD_IMPORT_DUA, stored != null && storedCheck(stored));
    if (!check || isImportKey(HeaderState.typeOf(body, stored))
        || !orgFilesSii(orgIdOf(body, stored), accountingDateOf(body, stored))) {
      return;
    }
    try {
      body.put(FIELD_SII_TYPE, DEFAULT_IMPORT_TYPE);
    } catch (JSONException e) {
      log.debug("[ETP-6284] Could not set the import SII invoice type: {}", e.getMessage());
    }
  }

  /**
   * The update counterpart of the SPA's {@code importDuaUncheckPatch}: an update that turns the
   * stored check off on an unlocked draft (the caller checked before) whose SII type is F5 / LC,
   * without naming a type itself, also writes F1 when the organization files SII for the invoice —
   * otherwise {@link #isImportDua} would still read the invoice as an import and it would go to SII
   * as F5. A type the caller sent in the same request wins. The write is declared on the context
   * ({@link NeoContext#markServerWritten}), so MCP {@code etendo_update} reports it as
   * {@code adjustedFields}. Not gated by the feature flag: turning the check off is always allowed.
   * Never throws.
   *
   * @param context the header update
   * @param body the update body (its data node)
   * @param stored the invoice before the update, an unlocked draft
   */
  static void revertTypeOnUncheck(NeoContext context, JSONObject body, Invoice stored) {
    if (!body.has(FIELD_IMPORT_DUA) || isYes(body.opt(FIELD_IMPORT_DUA)) || !storedCheck(stored)
        || callerSentType(context, body)) {
      return;
    }
    String previous = stored.getAeatsiiClaveTipoFc();
    if (!isImportKey(previous)
        || !orgFilesSii(orgIdOf(body, stored), accountingDateOf(body, stored))) {
      return;
    }
    try {
      body.put(FIELD_SII_TYPE, UNCHECK_TYPE);
      context.markServerWritten(FIELD_SII_TYPE, previous);
    } catch (JSONException e) {
      log.debug("[ETP-6284] Could not set the SII invoice type of an unchecked import: {}",
          e.getMessage());
    }
  }

  /**
   * Whether the caller named the SII invoice type in this request. On MCP the body may already
   * carry keys the callout re-fire added, so the caller's own values
   * ({@link NeoContext#ATTR_CLIENT_SENT_VALUES}) decide when present; on REST the body is what the
   * caller sent.
   */
  private static boolean callerSentType(NeoContext context, JSONObject body) {
    Object sent = context.getAttribute(NeoContext.ATTR_CLIENT_SENT_VALUES);
    if (sent instanceof JSONObject) {
      return ((JSONObject) sent).has(FIELD_SII_TYPE);
    }
    return body.has(FIELD_SII_TYPE);
  }

  /**
   * Before completing ({@code documentAction} CO), writes F5 on a stored draft that is an import
   * with the check on, has another SII invoice type and whose organization files SII for it: an
   * invoice saved before {@link #applyImportInvoiceType} existed, or completed right after a write
   * that did not touch the header, still completes as the SPA would complete it (its SIF tab sets
   * F5 on every open draft). Never throws.
   *
   * @param context the header request
   */
  static void alignInvoiceTypeBeforeCompletion(NeoContext context) {
    if (context == null || !InvoiceCalloutHelper.isInvoiceCompleteAction(context)
        || !SiiImportDuaFlag.isEnabled()) {
      return;
    }
    try {
      Invoice stored = readInvoice(context.getRecordId());
      if (stored == null || PurchaseInvoiceTaxExtension.isLocked(stored) || !storedCheck(stored)
          || isImportKey(stored.getAeatsiiClaveTipoFc()) || !orgFilesSii(stored)) {
        return;
      }
      stored.setAeatsiiClaveTipoFc(DEFAULT_IMPORT_TYPE);
      OBDal.getInstance().flush();
    } catch (RuntimeException e) {
      log.warn("[ETP-6284] Could not set F5 on import invoice {} before completion: {}",
          context.getRecordId(), e.getMessage());
    }
  }

  /**
   * The header fields this rule decides on create: the SII invoice type of an import with the
   * check on whose type is F5 / LC — the create callout's generic F1 is not a superseded default
   * the agent should send back.
   */
  static Set<String> governedCreateFields(NeoContext context) {
    try {
      JSONObject body = context == null ? null
          : PurchaseInvoiceTaxExtension.dataNode(context.getRequestBody());
      return body != null && HeaderState.flag(body, FIELD_IMPORT_DUA, false)
          && isImportKey(body.opt(FIELD_SII_TYPE)) ? Set.of(FIELD_SII_TYPE)
          : Collections.emptySet();
    } catch (RuntimeException e) {
      return Collections.emptySet();
    }
  }

  /**
   * Whether the write actually turns the check on: the body sends it on and the invoice did not
   * already have it (a create, or a stored check that is off). Re-sending {@code true} on an
   * already-checked invoice is not turning it on.
   */
  private static boolean turnsCheckOn(JSONObject body, Invoice stored) {
    return body != null && body.has(FIELD_IMPORT_DUA) && isYes(body.opt(FIELD_IMPORT_DUA))
        && (stored == null || !storedCheck(stored));
  }

  /**
   * Whether the organization of the stored invoice files SII for it (see
   * {@link #orgFilesSii(String, Date)}).
   */
  static boolean orgFilesSii(Invoice invoice) {
    if (invoice == null || invoice.getOrganization() == null) {
      return false;
    }
    Date date = invoice.getAccountingDate() != null ? invoice.getAccountingDate()
        : invoice.getInvoiceDate();
    return orgFilesSii(invoice.getOrganization().getId(), date);
  }

  /**
   * Whether the organization files SII for an invoice of that accounting date — Classic's own
   * criterion for a purchase invoice ({@code FacturasEventHandler.checkSIIValidations}): an active
   * SII configuration ({@link SIIUtils#getSiiConfigFromOrg}, which skips inactive rows) that is
   * "Acogida al SII" and whose adoption date ({@code AEATSIIConfig.fechaAcogidaSII}) is on or
   * before the accounting date. Both are read from the same configuration, looked up once. An
   * unknown date (a create that does not send one: GO defaults it to today) reads as adopted. Read
   * in admin mode: the SII configuration is not part of the caller's purchase-invoice access.
   * Never throws.
   *
   * @param orgId the invoice's organization
   * @param accountingDate the invoice's accounting date (else its invoice date), or {@code null}
   * @return {@code true} when DUA and Fecha DUA are required by SII for the invoice
   */
  static boolean orgFilesSii(String orgId, Date accountingDate) {
    if (StringUtils.isBlank(orgId)) {
      return false;
    }
    OBContext.setAdminMode(true);
    try {
      Organization org = OBDal.getInstance().get(Organization.class, orgId);
      AEATSIIConfig config = org == null ? null : SIIUtils.getSiiConfigFromOrg(org);
      if (config == null || !Boolean.TRUE.equals(config.isAcogidaAlSII())) {
        return false;
      }
      Date adoption = config.getFechaAcogidaSII();
      return adoption != null && (accountingDate == null || !accountingDate.before(adoption));
    } catch (RuntimeException e) {
      log.debug("[ETP-6284] SII config lookup failed for org {}: {}", orgId, e.getMessage());
      return false;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /** The organization once the write is applied: the body's, else the stored one, else the session's. */
  private static String orgIdOf(JSONObject body, Invoice stored) {
    String fromBody = idOf(body, FIELD_ORG);
    if (fromBody != null) {
      return fromBody;
    }
    if (stored != null && stored.getOrganization() != null) {
      return stored.getOrganization().getId();
    }
    Organization current = OBContext.getOBContext().getCurrentOrganization();
    return current == null ? null : current.getId();
  }

  /** A link the body names, as an id or as {@code {id}}; {@code null} when absent. */
  private static String idOf(JSONObject body, String field) {
    if (body == null || !body.has(field)) {
      return null;
    }
    JSONObject asObject = body.optJSONObject(field);
    String id = asObject != null ? asObject.optString("id", null) : body.optString(field, null);
    return StringUtils.trimToNull(id);
  }

  /**
   * The accounting date once the write is applied (Classic falls back to the invoice date): body
   * accounting date, stored accounting date, body invoice date, stored invoice date.
   */
  private static Date accountingDateOf(JSONObject body, Invoice stored) {
    Date accounting = dateOf(body, FIELD_ACCOUNTING_DATE);
    if (accounting == null && stored != null) {
      accounting = stored.getAccountingDate();
    }
    if (accounting != null) {
      return accounting;
    }
    Date invoiceDate = dateOf(body, FIELD_INVOICE_DATE);
    return invoiceDate != null || stored == null ? invoiceDate : stored.getInvoiceDate();
  }

  private static Date dateOf(JSONObject body, String field) {
    if (body == null || !body.has(field)) {
      return null;
    }
    return BankStatementsSupport.parseIsoDate(body.optString(field, null), null);
  }

  /**
   * The values of the four import fields once the write is applied: the request merged over the
   * stored invoice, never the stored values alone. So a save that turns the check off AND moves the
   * SII type away from F5 / LC in one request (what the SPA sends when the user unchecks an
   * import it checked itself) is no longer an import and needs no DUA.
   */
  static final class HeaderState {
    final boolean importDua;
    final boolean multiDua;
    final boolean hasDua;
    final boolean hasDuaDate;

    HeaderState(boolean importDua, boolean multiDua, boolean hasDua, boolean hasDuaDate) {
      this.importDua = importDua;
      this.multiDua = multiDua;
      this.hasDua = hasDua;
      this.hasDuaDate = hasDuaDate;
    }

    /** The body's value when it names the field (a null or blank clears it), else the stored one. */
    static HeaderState of(JSONObject body, Invoice stored) {
      boolean check = flag(body, FIELD_IMPORT_DUA, stored != null && storedCheck(stored));
      boolean importDua = check || isImportKey(typeOf(body, stored));
      boolean multiDua = flag(body, FIELD_MULTI_DUA,
          stored != null && Boolean.TRUE.equals(stored.isAeatsiiMultiDua()));
      boolean hasDua = present(body, FIELD_DUA,
          stored != null && StringUtils.isNotBlank(stored.getAeatsiiDua()));
      boolean hasDuaDate = present(body, FIELD_DUA_DATE,
          stored != null && stored.getAeatsiiFechaDua() != null);
      return new HeaderState(importDua, multiDua, hasDua, hasDuaDate);
    }

    /** The SII invoice type once the write is applied: the body's if it names it, else stored. */
    private static Object typeOf(JSONObject body, Invoice stored) {
      if (body != null && body.has(FIELD_SII_TYPE)) {
        return body.opt(FIELD_SII_TYPE);
      }
      return stored == null ? null : stored.getAeatsiiClaveTipoFc();
    }

    boolean missesDua() {
      return importDua && !multiDua && !(hasDua && hasDuaDate);
    }

    private static boolean flag(JSONObject body, String field, boolean fallback) {
      return body != null && body.has(field) ? isYes(body.opt(field)) : fallback;
    }

    private static boolean present(JSONObject body, String field, boolean fallback) {
      if (body == null || !body.has(field)) {
        return fallback;
      }
      Object value = body.opt(field);
      return value != null && !JSONObject.NULL.equals(value)
          && StringUtils.isNotBlank(String.valueOf(value));
    }
  }

  static boolean isYes(Object value) {
    if (value instanceof Boolean) {
      return (Boolean) value;
    }
    return value != null && ("Y".equals(value) || "true".equalsIgnoreCase(String.valueOf(value)));
  }

  private static Invoice readInvoice(String id) {
    // Caller's own access: an invoice the role cannot see is left to the default CRUD path.
    return StringUtils.isBlank(id) ? null : OBDal.getInstance().get(Invoice.class, id);
  }
}
