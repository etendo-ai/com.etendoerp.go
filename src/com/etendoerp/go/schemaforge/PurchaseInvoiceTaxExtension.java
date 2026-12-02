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

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import javax.servlet.http.HttpServletResponse;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.model.common.currency.Currency;
import org.openbravo.model.common.invoice.InvoiceTax;
import org.openbravo.model.financialmgmt.tax.TaxRate;

/**
 * ETP-6284 — guards on the tax lines ({@code C_InvoiceTax}) of a purchase invoice, the rows GO uses
 * as manual import-tax lines of an import with DUA. Bound by annotation, so the same rules hold on
 * every channel: REST single, {@code /batch} and MCP (all dispatch through
 * {@code NeoExtensionDispatcher}).
 *
 * <ul>
 *   <li><b>Create</b> always makes a manual row: {@code recalculate} is forced to {@code false}
 *       whatever the caller sent.</li>
 *   <li><b>Update / delete</b> of an automatic row ({@code Recalculate = 'Y'}, derived by the core
 *       from the invoice lines) is refused: the core would overwrite or recreate it anyway.</li>
 *   <li><b>Any write</b> is refused when the invoice is not a draft, is processed, or was already
 *       sent to SII ({@code aeatsiiIssent}) — the backend form of the SPA's
 *       {@code siiFieldReadOnly} plus its draft check ({@code useSifFieldPatcher.js}).</li>
 *   <li><b>Múltiple DUA</b> = Y on an import ("Importación con DUA" checked, or invoice type F5 /
 *       LC) of an organization that files SII for the invoice
 *       ({@link PurchaseInvoiceImportDua#orgFilesSii(Invoice)}): the row must carry DUA and Fecha
 *       DUA. For any other organization they are optional.
 *       Classic only fails at send time (its {@code InvoiceTaxEventHandler} check never throws);
 *       GO refuses the save instead.</li>
 *   <li><b>Import taxes only</b> (QA CP-21a): the {@code tax} of a row must be an import tax —
 *       "import" in its name, Classic's heuristic, the compensatory "=0%" ones included — the
 *       same filter the SPA's picker applies ({@code selectImportTaxOptions}). Answered through
 *       {@link #offersReference}, so the reference write validation refuses any other tax on
 *       every channel; the field's SELECTOR is served from the same predicate
 *       ({@link PurchaseInvoiceImportTaxSelector}), so {@code etendo_selectors} offers exactly
 *       what the write accepts and a refusal lists the import taxes on offer.</li>
 *   <li><b>Cuota = base x tipo</b> (QA CP-21a): the SPA shows {@code taxAmount} read-only, filled
 *       by Classic's {@code SL_InvoiceTax_Amt} callout. A create or update that sets the tax or
 *       the base gets that same amount (base x rate / 100, the invoice currency's price
 *       precision, HALF_UP) whatever {@code taxAmount} it sent; a different value sent by the
 *       caller is reported as {@code adjustedFields} on {@code etendo_create} and
 *       {@code etendo_update}, and neither the amount nor the base is reported as a superseded
 *       default ({@link #governedCreateFields}). {@code taxAmount} is optional on create
 *       ({@link #serverResolvedCreateFields}). A compensatory "=0%" row is left as sent: its
 *       amount is not base x rate (rate 0).</li>
 * </ul>
 *
 * <p>Nothing here names another entity; it is the customization of
 * {@code purchase-invoice/tax} only. See {@code neo-headless.md} §5.3.a for the binding.
 */
@NeoExtension(spec = "purchase-invoice", entity = "tax")
public class PurchaseInvoiceTaxExtension implements NeoHandler {

  static final String FIELD_RECALCULATE = InvoiceTax.PROPERTY_RECALCULATE;
  static final String FIELD_DUA = InvoiceTax.PROPERTY_AEATSIIDUA;
  static final String FIELD_DUA_DATE = InvoiceTax.PROPERTY_AEATSIIFECHADUA;
  static final String FIELD_INVOICE = InvoiceTax.PROPERTY_INVOICE;
  static final String FIELD_PARENT_ID = "parentId";
  static final String FIELD_TAX = InvoiceTax.PROPERTY_TAX;
  static final String FIELD_TAX_AMOUNT = InvoiceTax.PROPERTY_TAXAMOUNT;
  static final String FIELD_TAXABLE_AMOUNT = InvoiceTax.PROPERTY_TAXABLEAMOUNT;

  static final String MSG_LOCKED = "ETGO_PurchaseInvoiceTaxLocked";
  static final String MSG_AUTOMATIC = "ETGO_PurchaseInvoiceTaxAutomatic";
  static final String MSG_DUA_REQUIRED = "ETGO_PurchaseInvoiceTaxDuaRequired";

  private static final String METHOD_POST = "POST";
  private static final String METHOD_DELETE = "DELETE";
  private static final BigDecimal HUNDRED = new BigDecimal("100");
  private static final int DIVISION_SCALE = 12;
  private static final int DEFAULT_PRECISION = 2;

  /**
   * The tax picker of an import-tax row offers import taxes only (QA CP-21a): a tax whose name
   * does not read as an import tax is not offered, whatever the generic purchase-tax selector
   * would say. An import tax is left to the field's selector, which this customization serves
   * itself ({@link PurchaseInvoiceImportTaxSelector}: the generic one narrowed by the same
   * {@link #isImportTaxName}), so the write check and {@code etendo_selectors} agree.
   */
  @Override
  public Optional<Boolean> offersReference(String propertyName, String candidateId,
      Map<String, String> mergedRecord) {
    if (!FIELD_TAX.equals(propertyName) || StringUtils.isBlank(candidateId)) {
      return Optional.empty();
    }
    OBContext.setAdminMode(true);
    try {
      TaxRate tax = OBDal.getInstance().get(TaxRate.class, candidateId);
      return tax == null || isImportTaxName(tax.getName()) ? Optional.empty()
          : Optional.of(Boolean.FALSE);
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * {@code taxAmount} and {@code taxableAmount} are decided here on a create that names the tax,
   * the base and an amount ({@link #applyComputedTaxAmount}): the base stands as sent and the
   * amount derives from it, never the reverse. So neither create-callout proposal is a superseded
   * default — not the amount (the callout's base x rate is the rule itself), and not the base,
   * which {@code SL_InvoiceTax_Amt} back-computes from the sent amount (base 1000 with amount 999
   * proposed a base of 4757.14). A caller amount that differed is reported as an adjusted field.
   */
  @Override
  public Set<String> governedCreateFields(NeoContext context) {
    try {
      JSONObject body = context == null ? null : dataNode(context.getRequestBody());
      return body != null && body.has(FIELD_TAX_AMOUNT) && body.has(FIELD_TAX)
          && body.has(FIELD_TAXABLE_AMOUNT) ? Set.of(FIELD_TAX_AMOUNT, FIELD_TAXABLE_AMOUNT)
              : Collections.emptySet();
    } catch (RuntimeException e) {
      return Collections.emptySet();
    }
  }

  /**
   * {@code taxAmount} is mandatory in AD but derived from the base: the create callout cascade
   * ({@code SL_InvoiceTax_Amt}) fills it as base x rate and {@link #applyComputedTaxAmount} fixes
   * it to that same value, so {@code etendo_schema(view:"create")} lists it as optional
   * ({@code serverDefaulted}). A compensatory "=0%" row is the exception the agentPrompt states:
   * its amount is not base x rate, the caller sends it.
   */
  @Override
  public Set<String> serverResolvedCreateFields() {
    return Set.of(FIELD_TAX_AMOUNT);
  }

  @Override
  public NeoResponse handle(NeoContext context) {
    NeoResponse taxSelector = PurchaseInvoiceImportTaxSelector.handleIfTaxSelector(context);
    if (taxSelector != null) {
      return taxSelector;
    }
    if (context == null || !NeoEndpointType.CRUD.equals(context.getEndpointType())) {
      return null;
    }
    String method = context.getHttpMethod();
    boolean create = METHOD_POST.equals(method);
    boolean delete = METHOD_DELETE.equals(method);
    if (!create && !delete && !isUpdate(method)) {
      return null;
    }
    // ETP-6284: writes are part of the imports-with-DUA feature (reads are not gated). Evaluated
    // at request entry, while the request runs as the account owner.
    if (!SiiImportDuaFlag.isEnabled()) {
      return SiiImportDuaFlag.featureDisabled();
    }
    JSONObject body = dataNode(context.getRequestBody());
    // Read with the caller's own access (before admin mode), so a row or invoice the role cannot
    // see is left to the default CRUD path (404) instead of answering 409 and revealing it.
    InvoiceTax existing = create ? null : readTax(context.getRecordId());
    Invoice invoice = targetInvoice(create, body, existing);
    if (invoice == null) {
      // Unknown or invisible parent or row: the default CRUD path answers it (404 / validation).
      return null;
    }
    OBContext.setAdminMode(true);
    try {
      return checkWrite(invoice, existing, body, create, delete);
    } catch (JSONException e) {
      return NeoResponse.error(HttpServletResponse.SC_BAD_REQUEST,
          "Invalid tax line body: " + e.getMessage());
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private static boolean isUpdate(String method) {
    return "PUT".equals(method) || "PATCH".equals(method);
  }

  /** The invoice the write touches: the create's parent, else the existing row's invoice. */
  private static Invoice targetInvoice(boolean create, JSONObject body, InvoiceTax existing) {
    if (create) {
      return readInvoice(parentInvoiceId(body));
    }
    return existing == null ? null : existing.getInvoice();
  }

  /**
   * The guards of a write on a visible invoice: locked invoice, automatic row, then (create and
   * update only) the forced manual flag and the per-line DUA rule. {@code null} lets CRUD run.
   */
  private static NeoResponse checkWrite(Invoice invoice, InvoiceTax existing, JSONObject body,
      boolean create, boolean delete) throws JSONException {
    if (isLocked(invoice)) {
      return NeoMessageText.error(HttpServletResponse.SC_CONFLICT, MSG_LOCKED);
    }
    if (existing != null && Boolean.TRUE.equals(existing.isRecalculate())) {
      return NeoMessageText.error(HttpServletResponse.SC_CONFLICT, MSG_AUTOMATIC);
    }
    if (delete) {
      return null;
    }
    if (create && body != null) {
      body.put(FIELD_RECALCULATE, false);
    }
    if (requiresLineDua(invoice) && !hasDuaAndDate(body, existing)) {
      return NeoMessageText.error(HttpServletResponse.SC_BAD_REQUEST, MSG_DUA_REQUIRED);
    }
    applyComputedTaxAmount(invoice, existing, body);
    return null;
  }

  /**
   * Sets {@code taxAmount} to base x rate (Classic's {@code SL_InvoiceTax_Amt}) when the write
   * sets the tax, the base or the amount of a row whose tax is not a compensatory "=0%" one. The
   * tax and the base are the body's when it names them, else the stored row's. Leaves the body
   * alone when either is unknown (the default CRUD path validates a missing base or tax).
   */
  static void applyComputedTaxAmount(Invoice invoice, InvoiceTax existing, JSONObject body)
      throws JSONException {
    if (body == null || !(body.has(FIELD_TAX) || body.has(FIELD_TAXABLE_AMOUNT)
        || body.has(FIELD_TAX_AMOUNT))) {
      return;
    }
    TaxRate tax = taxOf(body, existing);
    BigDecimal base = baseOf(body, existing);
    if (tax == null || base == null || isCompensatoryTaxName(tax.getName())) {
      return;
    }
    body.put(FIELD_TAX_AMOUNT, taxAmountOf(base, tax.getRate(), pricePrecisionOf(invoice)));
  }

  /** base x rate / 100 at {@code scale}, HALF_UP — {@code SL_InvoiceTax_Amt}'s own arithmetic. */
  static BigDecimal taxAmountOf(BigDecimal base, BigDecimal rate, int scale) {
    BigDecimal effectiveRate = rate == null ? BigDecimal.ONE : rate;
    return base.multiply(effectiveRate).divide(HUNDRED, DIVISION_SCALE, RoundingMode.HALF_EVEN)
        .setScale(scale, RoundingMode.HALF_UP);
  }

  /** The invoice currency's price precision, as {@code SL_InvoiceTax_Amt} reads it. */
  private static int pricePrecisionOf(Invoice invoice) {
    Currency currency = invoice.getCurrency();
    Long precision = currency == null ? null : currency.getPricePrecision();
    return precision == null ? DEFAULT_PRECISION : precision.intValue();
  }

  private static TaxRate taxOf(JSONObject body, InvoiceTax existing) {
    if (!body.has(FIELD_TAX)) {
      return existing == null ? null : existing.getTax();
    }
    JSONObject asObject = body.optJSONObject(FIELD_TAX);
    String id = StringUtils.trimToNull(asObject != null ? asObject.optString("id", null)
        : body.optString(FIELD_TAX, null));
    return id == null ? null : OBDal.getInstance().get(TaxRate.class, id);
  }

  private static BigDecimal baseOf(JSONObject body, InvoiceTax existing) {
    if (!body.has(FIELD_TAXABLE_AMOUNT)) {
      return existing == null ? null : existing.getTaxableAmount();
    }
    Object raw = body.opt(FIELD_TAXABLE_AMOUNT);
    if (!isPresent(raw)) {
      return null;
    }
    try {
      return new BigDecimal(String.valueOf(raw).trim());
    } catch (NumberFormatException e) {
      return null; // not a number: the default CRUD path refuses it
    }
  }

  /**
   * Classic's import-tax heuristic (the SPA's {@code isImportTaxName} family): "import" in the
   * name, case- and accent-insensitive. There is no import flag on {@code C_Tax}.
   */
  static boolean isImportTaxName(String name) {
    return normalizeTaxName(name).contains("import");
  }

  /** A compensatory import tax of deferred VAT: an import tax with a "=0%" suffix. */
  static boolean isCompensatoryTaxName(String name) {
    String normalized = normalizeTaxName(name);
    return normalized.contains("import") && StringUtils.deleteWhitespace(normalized).contains("=0%");
  }

  private static String normalizeTaxName(String name) {
    return name == null ? "" : StringUtils.stripAccents(name).toLowerCase(Locale.ROOT);
  }

  /** A write body may come wrapped in {@code data} (as {@code NeoFieldFilter} also accepts). */
  static JSONObject dataNode(JSONObject body) {
    if (body == null) {
      return null;
    }
    JSONObject data = body.optJSONObject("data");
    return data != null ? data : body;
  }

  /**
   * The parent invoice of a create: {@code parentId} (what the SPA sends) or the {@code invoice}
   * link itself (what an agent may send), as an id or as {@code {id}}.
   */
  static String parentInvoiceId(JSONObject body) {
    if (body == null) {
      return null;
    }
    String parentId = StringUtils.trimToNull(body.optString(FIELD_PARENT_ID, null));
    if (parentId != null) {
      return parentId;
    }
    JSONObject asObject = body.optJSONObject(FIELD_INVOICE);
    if (asObject != null) {
      return StringUtils.trimToNull(asObject.optString("id", null));
    }
    return StringUtils.trimToNull(body.optString(FIELD_INVOICE, null));
  }

  /** Not a draft, processed, or already sent to SII: its tax lines are frozen. */
  static boolean isLocked(Invoice invoice) {
    return !"DR".equals(invoice.getDocumentStatus())
        || Boolean.TRUE.equals(invoice.isProcessed())
        || Boolean.TRUE.equals(invoice.isAeatsiiIssent());
  }

  /**
   * Múltiple DUA on an import — the "Importación con DUA" check or an SII import key (F5 / LC,
   * Classic's rule) — of an organization that files SII for the invoice: each tax line carries its
   * own DUA. The SII lookup runs last, only when the other conditions hold.
   */
  static boolean requiresLineDua(Invoice invoice) {
    return Boolean.TRUE.equals(invoice.isAeatsiiMultiDua())
        && PurchaseInvoiceImportDua.isImportDua(invoice)
        && PurchaseInvoiceImportDua.orgFilesSii(invoice);
  }

  /**
   * Whether the row will hold both values after the write: the body's value when it names the
   * field (a {@code null} or blank clears it), else the stored one.
   */
  static boolean hasDuaAndDate(JSONObject body, InvoiceTax existing) {
    boolean dua = body != null && body.has(FIELD_DUA)
        ? isPresent(body.opt(FIELD_DUA))
        : existing != null && StringUtils.isNotBlank(existing.getAeatsiiDua());
    boolean date = body != null && body.has(FIELD_DUA_DATE)
        ? isPresent(body.opt(FIELD_DUA_DATE))
        : existing != null && existing.getAeatsiiFechaDua() != null;
    return dua && date;
  }

  private static boolean isPresent(Object value) {
    return value != null && !JSONObject.NULL.equals(value)
        && StringUtils.isNotBlank(String.valueOf(value));
  }

  private static InvoiceTax readTax(String id) {
    return StringUtils.isBlank(id) ? null : OBDal.getInstance().get(InvoiceTax.class, id);
  }

  private static Invoice readInvoice(String id) {
    return id == null ? null : OBDal.getInstance().get(Invoice.class, id);
  }
}
