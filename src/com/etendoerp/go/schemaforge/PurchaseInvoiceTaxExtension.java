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
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.client.kernel.RequestContext;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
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
 *   <li><b>Tax required</b>: a create the caller sent without a {@code tax}, or an update that
 *       clears it, is refused (422 {@code validation_error}, with the import taxes on offer as
 *       {@code options}). A server default (a non-import tax) never stands in for it.</li>
 *   <li><b>Update / delete</b> of an automatic row ({@code Recalculate = 'Y'}, derived by the core
 *       from the invoice lines) is refused: the core would overwrite or recreate it anyway.</li>
 *   <li><b>Any write</b> is refused when the invoice is not a draft, is processed, or was already
 *       sent to SII ({@code aeatsiiIssent}) without being flagged "Modificada error registral"
 *       ({@code aeatsiiErrorRegistral}) — see {@link #areTaxRowsLocked(Invoice)}. The flag is
 *       what lets Classic's {@code AEATSII_REACTIVATE_INV} reactivate an invoice the AEAT
 *       accepted, so the reactivated draft can be corrected and resent as a modification (A1) of
 *       the same record (QA CP-27). The SPA applies the same rule
 *       ({@code importTaxRowsReadOnly} in {@code importDua.js}).</li>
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
 *   <li><b>Import invoices only</b>: a create or update of a row on an invoice that is not an
 *       import with DUA ({@link PurchaseInvoiceImportDua#isImportDua}) is refused with 422
 *       {@code validation_error} (field {@code tax}): the check must be saved on the invoice
 *       first. Deleting a row left on an invoice unchecked later stays allowed.</li>
 *   <li><b>Line number</b>: a create without a caller-sent {@code lineNo} gets max(line) + 10
 *       over the invoice's tax lines (10 on the first), as the DEFAULTS post-hook proposes
 *       ({@link #assignNextLineNo}).</li>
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
  /** Hints-catalog keys (neo_hints_{es,en}.properties, no AD_MESSAGE). */
  static final String MSG_TAX_REQUIRED = "purchaseInvoiceTaxRequired";
  static final String MSG_TAX_REQUIRED_HINT = "purchaseInvoiceTaxRequiredHint";
  static final String MSG_NO_INVOICE = "purchaseInvoiceTaxNoInvoice";
  static final String MSG_UNKNOWN_INVOICE = "purchaseInvoiceTaxUnknownInvoice";
  static final String MSG_NOT_IMPORT = "purchaseInvoiceTaxNotImport";
  static final String MSG_NOT_IMPORT_HINT = "purchaseInvoiceTaxNotImportHint";
  static final String FIELD_LINE_NO = InvoiceTax.PROPERTY_LINENO;
  private static final long LINE_STEP = 10L;

  static final String ERROR_VALIDATION = "validation_error";

  private static final int HTTP_UNPROCESSABLE = 422;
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

  /**
   * {@code tax} is the caller's choice: a create without one is refused ({@link #handle}), so
   * {@code etendo_schema(view:"create")} lists it as required, never {@code serverDefaulted}.
   */
  @Override
  public Set<String> callerRequiredCreateFields() {
    return Set.of(FIELD_TAX);
  }

  /**
   * The generic default of {@code tax} is a non-import tax, so {@code etendo_defaults} must not
   * offer it: a caller that echoed it would be refused. The row is never saved without a tax — the
   * create is refused instead ({@link #callerRequiredCreateFields}).
   */
  @Override
  public Set<String> createUnsetFields() {
    return Set.of(FIELD_TAX);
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
    if (create) {
      adoptQueryParentId(context, body);
    }
    // Read with the caller's own access (before admin mode), so a row or invoice the role cannot
    // see is left to the default CRUD path (404) instead of answering 409 and revealing it.
    InvoiceTax existing = create ? null : readTax(context.getRecordId());
    Invoice invoice = targetInvoice(create, body, existing);
    if (invoice == null) {
      // A create answers a missing parent itself: the default create of a tax line without its
      // invoice fails deep in the callouts with a 500. An unknown or foreign invoice never gets
      // here on REST, /batch or MCP: the write preflight (NeoReferenceOwnership) refuses it first
      // with 400 unknown_reference, query parentId included. The same 400 is kept below as a
      // defensive answer for a caller that skips the preflight. Updates and deletes of an unknown
      // or invisible row are left to the default CRUD path (404).
      return create ? missingParent(parentInvoiceId(body)) : null;
    }
    OBContext.setAdminMode(true);
    try {
      return checkWrite(context, invoice, existing, body, create, delete);
    } catch (JSONException e) {
      return NeoResponse.error(HttpServletResponse.SC_BAD_REQUEST,
          "Invalid tax line body: " + e.getMessage());
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * A REST create may name its invoice in the query string ({@code ?parentId=}), which the default
   * create does not read: copied into the body, so the guards below and the default create see
   * the same parent. A parent the body already names wins.
   */
  static void adoptQueryParentId(NeoContext context, JSONObject body) {
    if (body == null || parentInvoiceId(body) != null) {
      return;
    }
    String queryParent = queryParentId(context);
    if (queryParent != null) {
      try {
        body.put(FIELD_PARENT_ID, queryParent);
      } catch (JSONException e) {
        // a key and a string: cannot fail; the missing-parent answer covers it anyway
      }
    }
  }

  private static String queryParentId(NeoContext context) {
    Map<String, String> query = context.getQueryParams();
    String value = query == null ? null : StringUtils.trimToNull(query.get(FIELD_PARENT_ID));
    if (value != null) {
      return value;
    }
    HttpServletRequest request = RequestContext.get() != null ? RequestContext.get().getRequest()
        : null;
    return request == null ? null : StringUtils.trimToNull(request.getParameter(FIELD_PARENT_ID));
  }

  /**
   * 400 for a create without a readable invoice: none named at all, or (defensive only — the write
   * preflight answers it first with {@code unknown_reference}) one the caller cannot read. Never a
   * 404, so both paths answer the same status. Text in the request language (hints catalog).
   */
  private static NeoResponse missingParent(String parentId) {
    return NeoResponse.error(HttpServletResponse.SC_BAD_REQUEST, parentId == null
        ? NeoMessageText.text(MSG_NO_INVOICE)
        : NeoMessageText.text(MSG_UNKNOWN_INVOICE, new Object[] { parentId }));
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
  private static NeoResponse checkWrite(NeoContext context, Invoice invoice, InvoiceTax existing,
      JSONObject body, boolean create, boolean delete) throws JSONException {
    if (areTaxRowsLocked(invoice)) {
      return NeoMessageText.error(HttpServletResponse.SC_CONFLICT, MSG_LOCKED);
    }
    if (existing != null && Boolean.TRUE.equals(existing.isRecalculate())) {
      return NeoMessageText.error(HttpServletResponse.SC_CONFLICT, MSG_AUTOMATIC);
    }
    if (delete) {
      return null;
    }
    if (!PurchaseInvoiceImportDua.isImportDua(invoice)) {
      return notAnImport();
    }
    if (create && body != null) {
      body.put(FIELD_RECALCULATE, false);
    }
    if (create ? !callerSentTax(context, body) : clearsTax(body)) {
      return taxRequired(context, invoice);
    }
    if (requiresLineDua(invoice) && !hasDuaAndDate(body, existing)) {
      return NeoMessageText.error(HttpServletResponse.SC_BAD_REQUEST, MSG_DUA_REQUIRED);
    }
    applyComputedTaxAmount(invoice, existing, body);
    if (create) {
      assignNextLineNo(context, body, invoice.getId());
    }
    return null;
  }

  /**
   * A create without a caller-sent {@code lineNo} gets max(line) + 10 over the invoice's tax lines
   * ({@link #nextTaxLineNo}), the same number the DEFAULTS post-hook proposes. Without it the
   * generic default gave 10 whatever the invoice held: a {@code /batch} create duplicated an
   * existing line 10. A {@code lineNo} the caller sent is kept; on MCP (single and {@code /batch})
   * the defaults pass may already have put a generic one in the body, so the caller's key set
   * ({@link NeoContext#ATTR_CLIENT_PROVIDED_FIELDS}) decides. The read runs in the request's
   * session: an earlier create of the same {@code /batch} was flushed by its own insert, so two
   * rows in one batch get 10 and 20. Left as it is when the read fails.
   */
  static void assignNextLineNo(NeoContext context, JSONObject body, String invoiceId) {
    if (body == null || invoiceId == null || callerSent(context, body, FIELD_LINE_NO)) {
      return;
    }
    try {
      body.put(FIELD_LINE_NO, nextTaxLineNo(invoiceId));
    } catch (JSONException | RuntimeException e) {
      // the generic default stands
    }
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

  /**
   * DEFAULTS (REST {@code /tax/defaults} and MCP {@code etendo_defaults}, which both run this
   * post-hook): {@code tax} is dropped, with its identifier keys. Its generic default is a
   * non-import tax the write refuses, and the tax is the caller's choice
   * ({@link #callerRequiredCreateFields}). MCP already dropped it through
   * {@link #createUnsetFields}; this makes REST answer the same.
   */
  @Override
  public NeoResponse afterHandle(NeoContext context) {
    if (context == null || !NeoEndpointType.DEFAULTS.equals(context.getEndpointType())) {
      return null;
    }
    NeoResponse previous = context.getPreviousResult();
    JSONObject defaults = previous == null || previous.getHttpStatus() >= 400
        || previous.getBody() == null ? null : previous.getBody().optJSONObject("defaults");
    if (defaults == null) {
      return null;
    }
    for (String key : new java.util.ArrayList<>(keysOf(defaults))) {
      if (FIELD_TAX.equals(key) || key.startsWith(FIELD_TAX + "$")) {
        defaults.remove(key);
      }
    }
    proposeNextLineNo(defaults, defaultsParentId(context));
    return previous;
  }

  /**
   * The generic {@code lineNo} default ignores the invoice's existing tax lines (it proposed 10 on
   * an invoice with lines 10 and 20). Replaced by max(line) + 10 over the invoice's
   * {@code C_InvoiceTax} rows ({@link #nextTaxLineNo}, which a create without {@code lineNo} also
   * gets: {@link #assignNextLineNo}), automatic ones included — the SPA's own {@code nextTaxLineNo} and
   * Classic's {@code MAX(LINE)+10}. Read with the caller's access; left as it is without a parent
   * or when the read fails. Keeps the type the default came with (text or number).
   */
  static void proposeNextLineNo(JSONObject defaults, String invoiceId) {
    if (invoiceId == null) {
      return;
    }
    try {
      long next = nextTaxLineNo(invoiceId);
      Object current = defaults.opt(FIELD_LINE_NO);
      defaults.put(FIELD_LINE_NO, current instanceof String ? String.valueOf(next) : next);
    } catch (JSONException | RuntimeException e) {
      // the generic default stands
    }
  }

  /** max(line) + 10 over the invoice's tax lines, or 10 when it has none. */
  static long nextTaxLineNo(String invoiceId) {
    Long max = maxTaxLineNo(invoiceId);
    return (max == null ? 0L : max) + LINE_STEP;
  }

  /** The highest {@code Line} of the invoice's tax lines, or {@code null} when it has none. */
  static Long maxTaxLineNo(String invoiceId) {
    OBQuery<InvoiceTax> lines = OBDal.getInstance().createQuery(InvoiceTax.class,
        "as t where t.invoice.id = :invoiceId and t.lineNo is not null order by t.lineNo desc");
    lines.setNamedParameter("invoiceId", invoiceId);
    lines.setMaxResult(1);
    InvoiceTax last = lines.uniqueResult();
    return last == null ? null : last.getLineNo();
  }

  /** The invoice a DEFAULTS request is for: {@code parentId} of its query (REST and MCP alike). */
  private static String defaultsParentId(NeoContext context) {
    Map<String, String> query = context.getQueryParams();
    return query == null ? null : StringUtils.trimToNull(query.get(FIELD_PARENT_ID));
  }

  private static List<String> keysOf(JSONObject json) {
    List<String> keys = new java.util.ArrayList<>();
    java.util.Iterator<?> it = json.keys();
    while (it.hasNext()) {
      keys.add(String.valueOf(it.next()));
    }
    return keys;
  }

  /**
   * Whether the caller itself set a tax on this create. On MCP {@code etendo_create} (and
   * {@code /batch}) the mandatory-defaults pass runs before this pre-hook and may already have put
   * a server default in the body (a non-import tax: "Adquisición Bienes Inversión 10%"), so the
   * key set the caller sent ({@link NeoContext#ATTR_CLIENT_PROVIDED_FIELDS}) decides; on REST the
   * pre-hook runs first and the body is what the caller sent.
   */
  static boolean callerSentTax(NeoContext context, JSONObject body) {
    return body != null && hasReference(body.opt(FIELD_TAX))
        && callerSent(context, body, FIELD_TAX);
  }

  /**
   * Whether the caller itself sent a value for {@code field}: a present value in the body and,
   * when the request carries it (MCP single and {@code /batch}), the field among the keys the
   * caller sent ({@link NeoContext#ATTR_CLIENT_PROVIDED_FIELDS}).
   */
  static boolean callerSent(NeoContext context, JSONObject body, String field) {
    if (body == null || !isPresent(body.opt(field))) {
      return false;
    }
    Object provided = context == null ? null
        : context.getAttribute(NeoContext.ATTR_CLIENT_PROVIDED_FIELDS);
    return !(provided instanceof Collection) || ((Collection<?>) provided).contains(field);
  }

  /** An update that names {@code tax} with no value would leave the row without one. */
  static boolean clearsTax(JSONObject body) {
    return body != null && body.has(FIELD_TAX) && !hasReference(body.opt(FIELD_TAX));
  }

  private static boolean hasReference(Object value) {
    Object raw = value instanceof JSONObject ? ((JSONObject) value).opt("id") : value;
    return isPresent(raw);
  }

  /**
   * 422 for a row without a tax: the import tax is the caller's choice, never a server default.
   * Same shape as the not-offered refusal, {@code options} included (the first import taxes the
   * field's selector offers for this invoice), so the caller can pick one at once.
   */
  private static NeoResponse taxRequired(NeoContext context, Invoice invoice) throws JSONException {
    JSONObject error = new JSONObject()
        .put(NeoCrudHandler.KEY_STATUS, HTTP_UNPROCESSABLE)
        .put(NeoCrudHandler.KEY_ERROR, ERROR_VALIDATION)
        .put(NeoCrudHandler.KEY_DETAIL, NeoMessageText.text(MSG_TAX_REQUIRED))
        .put(NeoCrudHandler.KEY_FIELD, FIELD_TAX)
        .put("missingFields", new JSONArray().put(new JSONObject().put("name", FIELD_TAX)
            .put("type", "foreignKey").put("hasSelector", true)));
    JSONArray options = context == null ? null
        : NeoReferenceSelectorValidation.customizedOptions(context.getSfEntity(), FIELD_TAX,
            selectorContext(invoice));
    boolean listed = options != null && options.length() > 0;
    if (listed) {
      error.put(NeoInvalidReferenceResponse.KEY_OPTIONS, options);
    }
    String hint = NeoMessageText.text(MSG_TAX_REQUIRED_HINT);
    error.put(NeoCrudHandler.KEY_HINT, listed
        ? NeoReferenceSelectorValidation.withOptionsSentence(hint, FIELD_TAX) : hint);
    return NeoResponse.error(HTTP_UNPROCESSABLE, error);
  }

  /**
   * 422 for a create or update of a row on an invoice that is not an import with DUA
   * ({@link PurchaseInvoiceImportDua#isImportDua}: check not stored on and SII type not F5 / LC).
   * The check must be saved first; a row the SPA could otherwise save while the check was only on
   * in the unsaved form (FC1000070) is refused here on every channel. Delete is not refused: rows
   * left behind on an invoice unchecked later can still be removed.
   */
  private static NeoResponse notAnImport() throws JSONException {
    JSONObject error = new JSONObject()
        .put(NeoCrudHandler.KEY_STATUS, HTTP_UNPROCESSABLE)
        .put(NeoCrudHandler.KEY_ERROR, ERROR_VALIDATION)
        .put(NeoCrudHandler.KEY_DETAIL, NeoMessageText.text(MSG_NOT_IMPORT))
        .put(NeoCrudHandler.KEY_FIELD, FIELD_TAX)
        .put(NeoCrudHandler.KEY_HINT, NeoMessageText.text(MSG_NOT_IMPORT_HINT));
    return NeoResponse.error(HTTP_UNPROCESSABLE, error);
  }

  /** The record context the tax selector reads for a row of {@code invoice}. */
  private static Map<String, String> selectorContext(Invoice invoice) {
    Map<String, String> context = new HashMap<>();
    context.put("C_Invoice_ID", invoice.getId());
    context.put(FIELD_INVOICE, invoice.getId());
    if (invoice.getOrganization() != null) {
      context.put("AD_Org_ID", invoice.getOrganization().getId());
      context.put("organization", invoice.getOrganization().getId());
    }
    return context;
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

  /**
   * Not a draft, processed, or already sent to SII: the header's import data is frozen. Used by
   * {@link PurchaseInvoiceImportDua} for the header-side automatic type changes, which stay off
   * on a sent invoice even when it is flagged with a registral error: the DUA number and date
   * identify the F5 at the AEAT, so they cannot change in a modification of it.
   */
  static boolean isLocked(Invoice invoice) {
    return !"DR".equals(invoice.getDocumentStatus())
        || Boolean.TRUE.equals(invoice.isProcessed())
        || Boolean.TRUE.equals(invoice.isAeatsiiIssent());
  }

  /**
   * Whether the import tax rows of the invoice are frozen: not a draft, processed, or sent to SII
   * and not flagged "Modificada error registral". A reactivated draft carrying that flag is the
   * registral-error correction flow (Classic's {@code AEATSII_REACTIVATE_INV} only lets an
   * accepted invoice be reactivated with the flag on): its rows are corrected and the invoice is
   * resent as a modification of the same F5 (QA CP-27).
   */
  static boolean areTaxRowsLocked(Invoice invoice) {
    return !"DR".equals(invoice.getDocumentStatus())
        || Boolean.TRUE.equals(invoice.isProcessed())
        || (Boolean.TRUE.equals(invoice.isAeatsiiIssent())
            && !Boolean.TRUE.equals(invoice.isAeatsiiErrorRegistral()));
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
