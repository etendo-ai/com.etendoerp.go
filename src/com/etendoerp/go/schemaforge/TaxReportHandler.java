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

package com.etendoerp.go.schemaforge;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.currency.Currency;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.financialmgmt.accounting.coa.AcctSchema;

import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.go.schemaforge.util.NeoReportParam;

/**
 * NeoHandler for the Tax Report (Multidimensional Tax Report).
 *
 * Returns a structured JSON response with purchase and sales sections,
 * each containing three regions:
 *   - detail: flat rows grouped by tax rate (and optionally by BP)
 *   - summaryByCategory: aggregated by tax category
 *   - summaryByRate: aggregated by tax rate percentage, with per-BP breakdown
 *
 * <p><b>Dynamic view (ETP-6618).</b> While {@code dynamic-tax-report} is on for the account
 * ({@link TaxReportFlag}, evaluated at request entry), the answer is {@code data.view} alone,
 * built by {@link TaxReportView} over the same rows: groups per transaction side ({@code groupBy}
 * tax / category / rateContact), the {@code taxIds} / {@code taxCategoryIds} / {@code search}
 * filters, the invoice order, the KPI cards and the Etendo document-type names. The contact is
 * always the Razón Social ({@code c_bpartner.name}). The classic {@code purchase} / {@code sales}
 * sections are not built, and their inputs ({@code taxId}, {@code showDetails}, {@code groupByBp},
 * {@code bpNameType}) are neither declared nor read, on every channel (REST and MCP alike). Nor are
 * {@code taxType} (the report is always the deductible taxes: non-deductible ones, flagged
 * {@code istaxundeductable}, are excluded) and {@code currencyId} (every amount is in the
 * organization's currency); {@code transactionType} defaults to {@code S}, as the screen. Off,
 * the answer and the declared parameters are exactly the pre-ETP-6618 ones.
 *
 * <p>Bound by {@code @NeoExtension} since ETP-6618 (was {@code @Named("taxReportHandler")} through
 * {@code ETGO_SF_ENTITY.Java_Qualifier}). A report spec: {@code NeoRequestRouter} dispatches it
 * with {@code entityName = specName}, so the entity is named like the spec.
 *
 * URL: POST /sws/neo/tax-report
 */
@NeoExtension(spec = "tax-report", entity = "tax-report")
public class TaxReportHandler implements NeoHandler {

  private static final Logger log = LogManager.getLogger(TaxReportHandler.class);

  /**
   * {@code AD_Process} this report is the NEO surface of ("Multidimensional Tax Report").
   *
   * <p>Report specs of type {@code R} are NOT gated by the shared spec check: with no linked
   * {@code AD_Process} and no {@code AD_TAB_ID} on any entity, {@code hasReportSpecAccess}
   * falls through to a permissive allow (ETP-4596), which is a fail-open default. Every report
   * handler therefore carries its own check — {@code InventoryStockReportHandler} gates on its
   * window, {@code AgingReportHandler} on its OBUIAPP process — and this one carried none, so a
   * role with no window grants at all could read invoices, amounts, VAT rates and every
   * contact's tax id.</p>
   */
  private static final String TAX_REPORT_PROCESS_ID = "8C1331B9EC14CED7E040007F010119A0";

  // ---- Parameter name constants ----
  private static final String PARAM_DATE_FROM    = "dateFrom";
  private static final String PARAM_DATE_TO      = "dateTo";
  private static final String PARAM_DATE_TYPE    = "dateType";
  private static final String PARAM_CURRENCY_ID  = "currencyId";
  private static final String PARAM_TX_TYPE      = "transactionType";
  private static final String PARAM_TAX_TYPE     = "taxType";
  private static final String PARAM_TAX_ID       = "taxId";
  private static final String PARAM_BP_ID        = "bPartnerId";
  private static final String PARAM_ORG_ID       = "orgId";
  private static final String PARAM_SHOW_DETAILS = "showDetails";
  private static final String PARAM_GROUP_BY_BP  = "groupByBp";
  private static final String PARAM_BP_NAME_TYPE = "bpNameType";

  /** {@code transactionType} defaults: off both sides, on Ventas / Cobros (the view's default). */
  private static final String TX_TYPE_BOTH = "B";
  private static final String TX_TYPE_SALES = "S";

  /** The {@code taxType} of the deductible taxes; the only one the dynamic view reports. */
  private static final String TAX_TYPE_TAX = "tax";

  /** The {@code bpNameType} that reads {@code c_bpartner.name}, the Razón Social GO shows. */
  private static final String BP_NAME_COMMERCIAL = "commercial";

  // ---- JSON field name constants ----
  private static final String F_TAX_NAME  = "taxName";
  private static final String F_RATE      = "rate";
  private static final String F_TAX_BASE  = "taxBaseAmt";
  private static final String F_TAX_AMT   = "taxAmt";
  private static final String F_TOTAL_AMT = "totalAmt";
  private static final String F_BP_GROUPS = "bpGroups";
  private static final String F_PARTNER   = "bPartner";
  private static final String F_BP_COUNT  = "bpCount";
  private static final String F_TAXES     = "taxes";

  // -------------------------------------------------------------------------
  // NeoHandler entry point
  // -------------------------------------------------------------------------

  /**
   * The report's input contract (ETP-4793 / IMP-19).
   *
   * <p>Every entry below is a key {@link #parseParams} actually reads, with the fallback it
   * applies. The two dates are the only mandatory ones — {@link #executeReport} rejects the call
   * without them, or with dates that are not {@code yyyy-MM-dd} or are inverted, with a 400 — and the enums are the values the SQL genuinely branches on. Declaring the
   * closed sets matters more here than anywhere: {@code dateType} is compared with
   * {@code "acct".equals(…)}, so any unrecognised value silently means "invoice date" and quietly
   * changes which period the figures belong to.</p>
   */
  @Override
  public Optional<List<NeoReportParam>> reportParameters() {
    // ETP-6618: with dynamic-tax-report on, what the dynamic view offers, the MCP offers: the
    // classic-only inputs (taxId, showDetails, groupByBp, bpNameType) are not declared, the
    // view's are. Off, the pre-ETP-6618 list in its pre-ETP-6618 order.
    boolean dynamic = dynamicViewEnabled();
    List<NeoReportParam> params = new ArrayList<>();
    params.add(NeoReportParam.required(PARAM_DATE_FROM, NeoReportParam.TYPE_DATE,
        "Start of the reporting period, inclusive."));
    params.add(NeoReportParam.required(PARAM_DATE_TO, NeoReportParam.TYPE_DATE,
        "End of the reporting period, inclusive."));
    params.add(TaxReportView.dateTypeParameter(PARAM_DATE_TYPE, dynamic));
    // The dynamic view opens on Ventas / Cobros, so its MCP default is S as well; off, B.
    params.add(NeoReportParam.options(PARAM_TX_TYPE,
        "Transactions to include: 'B' both, 'P' purchases only, 'S' sales only (default: "
            + (dynamic ? TX_TYPE_SALES : TX_TYPE_BOTH) + ").",
        List.of("B", "P", "S")));
    if (!dynamic) {
      // On, the report is always the deductible taxes (non-deductible ones such as RE in
      // purchases, REBU or IGIC implicito are excluded): taxType is neither offered nor read.
      params.add(NeoReportParam.options(PARAM_TAX_TYPE,
          "Tax family: 'tax' VAT and similar, 'withholding' withholdings (default: tax).",
          List.of(TAX_TYPE_TAX, "withholding")));
      params.add(NeoReportParam.optional(PARAM_TAX_ID, NeoReportParam.TYPE_STRING,
          "Restrict to one C_Tax id. Default: every tax."));
    }
    params.add(NeoReportParam.optional(PARAM_BP_ID, NeoReportParam.TYPE_STRING,
        "Restrict to these business partners: one C_BPartner id, or several separated by "
            + "commas. Default: every partner."));
    params.add(NeoReportParam.optional(PARAM_ORG_ID, NeoReportParam.TYPE_STRING,
        "Organization id to report on, readable by your role. Default: the session's "
            + "organization."));
    if (!dynamic) {
      // On, every amount is in the organization's currency: currencyId is neither offered nor read.
      params.add(NeoReportParam.optional(PARAM_CURRENCY_ID, NeoReportParam.TYPE_STRING,
          "Currency id (C_Currency) every amount is CONVERTED to, so invoices issued in other "
              + "currencies are summed in one currency (same as Classic and the SPA). Default: "
              + "the organization's general-ledger currency, else the client's currency."));
    }
    if (dynamic) {
      params.addAll(TaxReportView.parameters());
    } else {
      // The inputs only the classic answer reads (purchase / sales sections, contact name).
      params.add(NeoReportParam.optional(PARAM_SHOW_DETAILS, NeoReportParam.TYPE_BOOLEAN,
          "Include the per-invoice detail rows alongside the summaries (default: false)."));
      params.add(NeoReportParam.optional(PARAM_GROUP_BY_BP, NeoReportParam.TYPE_BOOLEAN,
          "Break each tax rate down by business partner (default: false)."));
      params.add(NeoReportParam.options(PARAM_BP_NAME_TYPE,
          "Which partner name to show: 'commercial' the trading name, 'legal' the registered "
              + "name (default: commercial).",
          List.of(BP_NAME_COMMERCIAL, "legal")));
    }
    return Optional.of(params);
  }

  /**
   * Whether the dynamic view ({@code dynamic-tax-report}) is on for the request user. The one
   * place the handler asks {@link TaxReportFlag}; a seam for unit tests.
   *
   * @return {@code true} only when the flag resolves to on
   */
  boolean dynamicViewEnabled() {
    return TaxReportFlag.isEnabled();
  }

  @Override
  public boolean isAccessibleForCurrentRole() {
    return NeoAccessHelper.hasProcessAccess(TAX_REPORT_PROCESS_ID);
  }

  @Override
  public NeoResponse handle(NeoContext context) {
    if (!isAccessibleForCurrentRole()) {
      return NeoResponse.error(403, "Access denied");
    }
    if ("GET".equals(context.getHttpMethod())) {
      return describeReport();
    }
    if ("POST".equals(context.getHttpMethod())) {
      return executeReport(context);
    }
    return NeoResponse.error(405, "Method not allowed");
  }

  // -------------------------------------------------------------------------
  // GET — describe
  // -------------------------------------------------------------------------

  private NeoResponse describeReport() {
    try {
      JSONObject desc = new JSONObject();
      desc.put("name", "Tax Report");
      desc.put("description",
          "Multidimensional tax report showing VAT and withholding transactions");
      return NeoResponse.ok(desc);
    } catch (JSONException e) {
      log.error("Error building tax report descriptor", e);
      return NeoResponse.error(500, "Internal Server Error");
    }
  }

  // -------------------------------------------------------------------------
  // POST — execute
  // -------------------------------------------------------------------------

  private NeoResponse executeReport(NeoContext context) {
    try {
      JSONObject body = context.getRequestBody();
      if (body == null) {
        return NeoResponse.error(400, "Request body is required");
      }
      NeoResponse orgError = validateRequestedOrgId(body.optString(PARAM_ORG_ID, ""));
      if (orgError != null) {
        return orgError;
      }

      // ETP-6659: missing, malformed (not yyyy-MM-dd) or inverted dates are a 400 before anything
      // is resolved or queried, like every other SQL report. After the org check on purpose.
      NeoResponse dateError = AbstractSqlReportHandler.validateDateRange(body);
      if (dateError != null) {
        return dateError;
      }

      // ETP-6618: evaluated once, at request entry. Off, nothing below differs from before.
      boolean dynamic = dynamicViewEnabled();
      ReportParams p = parseParams(body, dynamic);
      if (dynamic) {
        // An unknown groupBy / sort / sortDirection is refused with the accepted values, so an
        // agent can correct it, instead of silently answering the default.
        NeoResponse invalid = TaxReportView.validateOptions(body);
        if (invalid != null) {
          return invalid;
        }
        // The dynamic view always shows the Razón Social (c_bpartner.name), and its tax filter is
        // taxIds: the classic-only inputs are not declared, so they are not read either.
        p.ignoreClassicOnlyInputs(BP_NAME_COMMERCIAL);
        // One dateType set for screen and MCP (acct | operation); the legacy 'invoiced' still works.
        p.dateType = TaxReportView.normalizeDateType(body.optString(PARAM_DATE_TYPE, ""));
      }

      SideRows rows = querySides(p);
      TaxReportView.Options view = null;
      if (dynamic) {
        view = TaxReportView.Options.parse(body, p.dateType, p.transactionType);
        rows.keep(view);
      }

      JSONObject data = new JSONObject();
      if (view != null) {
        // ETP-6618: on, the answer is the dynamic view alone, the same for the screen and the MCP.
        data.put("view", TaxReportView.build(rows.includePurchase ? rows.purchase : null,
            rows.includeSales ? rows.sales : null, view, TaxReportView.catalogLabels()));
      } else {
        data.put("purchase", buildSection(rows.purchase, p.showDetails, p.groupByBp));
        data.put("sales",    buildSection(rows.sales,    p.showDetails, p.groupByBp));
      }

      JSONObject responseData = new JSONObject();
      responseData.put("data", data);
      responseData.put("meta", buildMeta(p, dynamic));

      JSONObject wrapper = new JSONObject();
      wrapper.put("response", responseData);
      return NeoResponse.ok(wrapper);

    } catch (Exception e) {
      // ETP-6659: the failure is classified, so a missing exchange rate answers 422 business_rule,
      // which the caller can fix. An unrecognised failure stays a 500 logged at ERROR with its stack.
      return NeoErrorResponses.fromException(e, context.getHttpMethod(), "Tax report", null);
    }
  }

  // -------------------------------------------------------------------------
  // Parameter parsing
  // -------------------------------------------------------------------------

  /**
   * Reads the request body. With the dynamic view on ({@code dynamic}) {@code taxType} and
   * {@code currencyId} are not declared, so a sent value is ignored: the report is always the
   * deductible taxes, in the organization's currency (the same default an omitted
   * {@code currencyId} resolves to off). {@code transactionType} defaults to {@code S} on, {@code B}
   * off.
   */
  private ReportParams parseParams(JSONObject body, boolean dynamic) {
    ReportParams p     = new ReportParams();
    p.dateFrom         = body.optString(PARAM_DATE_FROM, "");
    p.dateTo           = body.optString(PARAM_DATE_TO, "");
    p.dateType         = body.optString(PARAM_DATE_TYPE, "acct");
    p.transactionType  = body.optString(PARAM_TX_TYPE,
        dynamic ? TX_TYPE_SALES : TX_TYPE_BOTH);
    p.taxType          = dynamic ? TAX_TYPE_TAX : body.optString(PARAM_TAX_TYPE, TAX_TYPE_TAX);
    p.taxId            = body.optString(PARAM_TAX_ID, "");
    p.bPartnerRaw      = body.optString(PARAM_BP_ID, "");
    p.showDetails      = body.optBoolean(PARAM_SHOW_DETAILS, false);
    p.groupByBp        = body.optBoolean(PARAM_GROUP_BY_BP, false);
    p.bpNameType       = body.optString(PARAM_BP_NAME_TYPE, BP_NAME_COMMERCIAL);
    p.orgId            = resolveOrgId(body);
    p.currencyId       = dynamic ? "" : body.optString(PARAM_CURRENCY_ID, "");
    if (p.currencyId.isEmpty()) {
      // Without a target currency nothing is converted and a USD invoice is added to a EUR
      // one as if they were the same money. The SPA always sends one; an MCP caller that
      // omits it gets the org's general-ledger currency (falling back to the client's), as the
      // parameter description promises. p.orgId is already resolved above, so the report stays
      // scoped to the same organization the query itself filters on.
      p.currencyId     = resolveDefaultCurrencyId(p.orgId);
    }
    p.currencySymbol   = resolveCurrencySymbol(p.currencyId);
    return p;
  }

  // -------------------------------------------------------------------------
  // SQL query
  // -------------------------------------------------------------------------

  /** The rows of each side the transaction type asks for; a side left out stays empty. */
  private static SideRows querySides(ReportParams p) throws JSONException, SQLException {
    String dateColumn = TaxReportView.DATE_TYPE_ACCT.equals(p.dateType) ? "i.dateacct"
        : "i.dateinvoiced";
    SideRows rows = new SideRows();
    rows.includePurchase = "B".equals(p.transactionType) || "P".equals(p.transactionType);
    rows.includeSales    = "B".equals(p.transactionType) || "S".equals(p.transactionType);
    if (rows.includePurchase) {
      rows.purchase = queryRows(dateColumn, "N", p);
    }
    if (rows.includeSales) {
      rows.sales = queryRows(dateColumn, "Y", p);
    }
    return rows;
  }

  private static List<TaxRow> queryRows(String dateColumn, String isSOTrx, ReportParams p)
      throws JSONException, SQLException {

    String bpNameCol = resolveBpNameCol(p.bpNameType);
    ConversionClauses cc = buildConversionClauses(dateColumn, p);
    List<Object> params = new ArrayList<>();
    StringBuilder sql = buildBaseSql(bpNameCol, cc, dateColumn);
    appendBaseParams(cc, isSOTrx, p, params);
    appendOptionalFilters(sql, params, p);
    sql.append("ORDER BY t.name, bp.name, i.documentno");

    int scale = cc.convertCurrency ? NeoCurrencyPrecision.scaleOfCurrencyId(p.currencyId)
        : TaxRow.NO_ROUNDING;
    return executeQuery(sql.toString(), params, scale);
  }

  private static String resolveBpNameCol(String bpNameType) {
    return "legal".equals(bpNameType)
        ? "COALESCE(NULLIF(bp.name2,''), bp.name)"
        : "bp.name";
  }

  /** Holds the SELECT/JOIN fragments that change when currency conversion is requested. */
  private static class ConversionClauses {
    boolean convertCurrency;
    String  taxBaseCol  = "it.taxbaseamt";
    String  taxAmtCol   = "it.taxamt";
    String  totalCol    = "i.grandtotal";
    String  rateJoin    = "";
  }

  // Amounts are stored in the DOCUMENT's currency, so invoices issued in a foreign
  // currency have to be converted to the currency the user picked before they can be
  // summed together. Without this, a USD invoice and a EUR invoice were added up raw.
  //
  // ETP-6618 / ETP-6744 (CP-7): DELIBERATE DIVERGENCE from Etendo Classic's OBMTR30 Invoice Tax
  // Report (org.openbravo.module.invoiceTaxReportEnhanced30, Utility.java), which rounds EVERY
  // converted line through C_CURRENCY_CONVERT_RATE, which rounds amount times rate to the
  // currency precision, and then sums the rounded rows. Here the conversion is NOT rounded per line: the SQL returns the exact
  // converted amount and the rounding happens ONCE per aggregate in Java, like the Modelo 303
  // does per box (see TaxRow.rounded and sum). Two 21 % taxes of an invoice in USD (21.03 and
  // 36.14, 1 EUR = 1.0754 USD) are 19.5555 + 33.6061 = 53.1616 -> 53.16, where per-line rounding
  // gave 19.56 + 33.61 = 53.17. The rate lookup itself is the same as Classic's:
  //   - the invoice-specific rate (c_conversion_rate_document, crd.rate) wins over the general
  //     one, which is the Spot rate of the client level (no rate type, organization zero), as
  //     OBMTR30 asks for it from the C_CURRENCY_RATE function;
  //   - the conversion date is the report's own date column — accounting date by default —
  //     NOT dateinvoiced, as Classic.
  // The conversion keeps C_CURRENCY_CONVERT_RATE's shortcuts: a zero or NULL amount, or an
  // invoice already in the target currency, is returned untouched (so no rate is looked up and
  // none can be missing). C_CURRENCY_RATE raises the same 'no conversion rate' error the old
  // call did, so a missing rate still fails the side with a 422 business_rule (ETP-6659).
  //
  // follow-up: Decide the tax report behaviour when an exchange rate is missing
  // (today a missing rate fails the side with a 422 business_rule, ETP-6659).
  // A NULL target currency would blank out every amount, so the raw columns are only
  // emitted when there is truly no currency to convert to — parseParams already fell back
  // to the org's general-ledger currency, then the client's, so in practice that is only the
  // System client (which has neither).
  private static ConversionClauses buildConversionClauses(String dateColumn, ReportParams p) {
    ConversionClauses cc = new ConversionClauses();
    cc.convertCurrency = !p.currencyId.isEmpty();
    if (cc.convertCurrency) {
      cc.taxBaseCol = currencyConvert("it.taxbaseamt", dateColumn);
      cc.taxAmtCol  = currencyConvert("it.taxamt",     dateColumn);
      cc.totalCol   = currencyConvert("i.grandtotal",  dateColumn);
      // cv carries the target currency and the client ONCE (two placeholders), so the three
      // converted columns and the document-rate join read them instead of binding them again.
      // The document-rate join is constrained to this invoice's exact currency pair so it can
      // never match more than one row and silently duplicate the invoice (which would inflate
      // every total). Classic instead lets the join fan out and filters afterwards in its
      // WHERE; restricting it here is equivalent for a matching rate and safer.
      cc.rateJoin =
          "  CROSS JOIN (SELECT CAST(? AS VARCHAR) AS cur_to, CAST(? AS VARCHAR) AS client_id) cv " +
          "  LEFT JOIN c_conversion_rate_document crd " +
          "    ON crd.c_invoice_id      = i.c_invoice_id " +
          "   AND crd.c_currency_id     = i.c_currency_id " +
          "   AND crd.c_currency_id_to  = cv.cur_to " +
          "   AND crd.isactive          = 'Y' ";
    }
    return cc;
  }

  private static StringBuilder buildBaseSql(String bpNameCol, ConversionClauses cc, String dateColumn) {
    return new StringBuilder(
        "SELECT " +
        "  t.c_tax_id            AS tax_id, " +
        "  t.name                AS tax_name, " +
        "  t.rate                AS rate, " +
        "  tc.c_taxcategory_id   AS tax_category_id, " +
        "  tc.name               AS tax_category_name, " +
        "  bp.c_bpartner_id      AS bp_id, " +
        "  " + bpNameCol + "     AS bp_name, " +
        "  COALESCE(bp.taxid,'') AS bp_taxid, " +
        // Country is localized via c_country_trl (ETP-5013), same pattern as
        // FinancialAccountTransactionsHandler.loadTrxTypes()'s ad_ref_list_trl join.
        // COALESCE falls back to the base name for the handful of countries with no
        // translation row (proper nouns like Curaçao) — never blank.
        // Region deliberately has NO equivalent: Etendo core ships no c_region_trl
        // table at all, so a province name has nowhere to be translated from. Classic
        // renders it untranslated too ("A CORUÑA" in both languages) — matching that
        // IS the correct behaviour here, not a gap.
        "  COALESCE(ctryt.name, ctry.name, '') AS bp_country, " +
        "  COALESCE(reg.name,'')  AS bp_region, " +
        "  i.c_invoice_id        AS invoice_id, " +
        "  i.documentno          AS doc_no, " +
        // Doc type is localized via ad_ref_list_trl on c_doctype.docbasetype
        // (ETP-5013 follow-up) — the same AD_Reference_ID=183 join Journal
        // Entries' own SQL now uses, just done in Java here since Tax Report
        // is a NeoHandler, not a source:sql report. dt is an INNER JOIN
        // (c_doctypetarget_id is NOT NULL on c_invoice), so docbasetype is
        // always populated — no table-name fallback needed like Journal
        // Entries' fact_acct case. COALESCE falls back to the base
        // ad_ref_list name, then the raw c_doctype name, never blank.
        "  COALESCE(dbtt.name, dbt.name, dt.name) AS doc_type, " +
        // ETP-6618: what the dynamic view needs to name the document the Etendo way (Factura
        // [rectificativa] de venta / de compra). Neither column carries a '?', so the positional
        // bindings below are unchanged. EM_Etsg_Isrectificative belongs to the OPTIONAL module
        // com.etendoerp.sif.general: it is read only when RectificativeSupport says the column exists
        // (a SELECT on a missing column aborts the whole shared transaction; COALESCE does not help),
        // else the literal 'N' (rectificative then comes from the ARC / APC doc base type only).
        "  dt.docbasetype        AS doc_base_type, " +
        "  " + RectificativeSupport.isRectificativeSql("dt") + " AS doc_is_rectificative, " +
        "  TO_CHAR(i.dateinvoiced,'YYYY-MM-DD') AS doc_date, " +
        "  TO_CHAR(i.dateacct,   'YYYY-MM-DD') AS acct_date, " +
        "  " + cc.taxBaseCol + "    AS tax_base_amt, " +
        "  " + cc.taxAmtCol  + "    AS tax_amt, " +
        "  " + cc.totalCol   + "    AS total_amt " +
        "FROM c_invoicetax it " +
        "  JOIN c_invoice i      ON i.c_invoice_id = it.c_invoice_id " +
        "  JOIN c_tax t          ON t.c_tax_id = it.c_tax_id " +
        "  JOIN c_taxcategory tc ON tc.c_taxcategory_id = t.c_taxcategory_id " +
        "  JOIN c_bpartner bp    ON bp.c_bpartner_id = i.c_bpartner_id " +
        "  JOIN c_doctype dt     ON dt.c_doctype_id = i.c_doctypetarget_id " +
        "  LEFT JOIN c_bpartner_location bpl " +
        "    ON bpl.c_bpartner_location_id = i.c_bpartner_location_id " +
        "  LEFT JOIN c_location loc ON loc.c_location_id = bpl.c_location_id " +
        "  LEFT JOIN c_country ctry ON ctry.c_country_id = loc.c_country_id " +
        "  LEFT JOIN c_region reg   ON reg.c_region_id = loc.c_region_id " +
        cc.rateJoin +
        // Placed AFTER rateJoin on purpose: placeholders are positional (see
        // appendBaseParams' comment), so this '?' must land between the conversion
        // params and the WHERE params. Putting the join up next to c_country instead
        // would silently shift every conversion binding by two.
        "  LEFT JOIN c_country_trl ctryt ON ctryt.c_country_id = ctry.c_country_id " +
        "    AND ctryt.ad_language = ? " +
        // Same positional-param discipline as ctryt above — this join and its
        // '?' must stay right after it, still before the WHERE params.
        "  LEFT JOIN ad_ref_list dbt ON dbt.ad_reference_id = '183' AND dbt.value = dt.docbasetype " +
        "  LEFT JOIN ad_ref_list_trl dbtt ON dbtt.ad_ref_list_id = dbt.ad_ref_list_id " +
        "    AND dbtt.ad_language = ? " +
        "WHERE i.docstatus IN ('CO','CL') " +
        "  AND i.isactive = 'Y' " +
        "  AND i.issotrx = ? " +
        "  AND i.ad_client_id = ? " +
        "  AND i.ad_org_id = ? " +
        "  AND " + dateColumn + " >= TO_DATE(?,'YYYY-MM-DD') " +
        "  AND " + dateColumn + " <= TO_DATE(?,'YYYY-MM-DD') "
    );
  }

  // Placeholders are positional, and the conversion ones live in the FROM clause (the cv
  // derived table, the SELECT list has none) — which comes BEFORE the WHERE — so they must be
  // bound first. Order: (target currency, client) once, then the c_country_trl language, then
  // the ad_ref_list_trl language, then the WHERE params.
  private static void appendBaseParams(ConversionClauses cc, String isSOTrx, ReportParams p,
      List<Object> params) {
    String clientId = OBContext.getOBContext().getCurrentClient().getId();
    if (cc.convertCurrency) {
      params.add(p.currencyId);
      params.add(clientId);
    }

    // c_country_trl's language (ETP-5013) — the GO locale NeoAuthenticator already
    // applied to the OBContext from the request's Accept-Language header, exactly
    // the language the window selectors translate with (NeoLanguage/NeoTrl). Bound
    // here, after the conversion params and before the WHERE ones, to match where
    // its '?' sits in buildBaseSql.
    String language = OBContext.getOBContext().getLanguage().getLanguage();
    params.add(language);

    // ad_ref_list_trl's language for doc_type (ETP-5013 follow-up) — same value,
    // bound again right after ctryt's, matching where its own '?' sits in
    // buildBaseSql (immediately after the c_country_trl join).
    params.add(language);

    params.add(isSOTrx);
    params.add(clientId);
    params.add(p.orgId);
    params.add(p.dateFrom);
    params.add(p.dateTo);
  }

  private static void appendOptionalFilters(StringBuilder sql, List<Object> params, ReportParams p) {
    if (!p.taxId.isEmpty()) {
      sql.append("  AND t.c_tax_id = ? ");
      params.add(p.taxId);
    }

    if (!p.bPartnerRaw.isEmpty()) {
      String[] bpIds = p.bPartnerRaw.split(",");
      sql.append("  AND bp.c_bpartner_id IN (");
      for (int i = 0; i < bpIds.length; i++) {
        if (i > 0) sql.append(",");
        sql.append("?");
        params.add(bpIds[i].trim());
      }
      sql.append(") ");
    }

    sql.append(p.taxTypePredicate());
  }


  private static List<TaxRow> executeQuery(String sql, List<Object> params, int scale)
      throws SQLException, JSONException {
    Connection conn = OBDal.getInstance().getConnection();
    List<TaxRow> rows = new ArrayList<>();

    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.size(); i++) {
        ps.setObject(i + 1, params.get(i));
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(mapRow(rs, scale));
        }
      }
    }
    return rows;
  }

  private static TaxRow mapRow(ResultSet rs, int scale) throws JSONException, SQLException {
    TaxRow row         = new TaxRow();
    row.taxId          = rs.getString("tax_id");
    row.taxName        = rs.getString("tax_name");
    row.rate           = rs.getBigDecimal("rate");
    row.taxCategoryId  = rs.getString("tax_category_id");
    row.taxCategoryName= rs.getString("tax_category_name");
    row.bPartnerId     = rs.getString("bp_id");
    row.bPartner       = rs.getString("bp_name");
    row.bpTaxId        = rs.getString("bp_taxid");
    row.bpCountry      = rs.getString("bp_country");
    row.bpRegion       = rs.getString("bp_region");
    row.invoiceId      = rs.getString("invoice_id");
    row.docNo          = rs.getString("doc_no");
    row.docType        = rs.getString("doc_type");
    row.docBaseType    = rs.getString("doc_base_type");
    row.docIsRectificative = rs.getString("doc_is_rectificative");
    row.docDate        = rs.getString("doc_date");
    row.acctDate       = rs.getString("acct_date");
    row.taxBaseAmt     = nullSafe(rs.getBigDecimal("tax_base_amt"));
    row.taxAmt         = nullSafe(rs.getBigDecimal("tax_amt"));
    row.totalAmt       = nullSafe(rs.getBigDecimal("total_amt"));
    row.scale          = scale;
    return row;
  }

  // -------------------------------------------------------------------------
  // Section builder
  // -------------------------------------------------------------------------

  private JSONObject buildSection(List<TaxRow> rows, boolean showDetails, boolean groupByBp)
      throws JSONException {
    JSONObject section = new JSONObject();
    section.put("detail",            showDetails ? buildDetail(rows, groupByBp) : new JSONArray());
    section.put("summaryByCategory", buildSummaryByCategory(rows));
    section.put("summaryByRate",     buildSummaryByRate(rows));
    return section;
  }

  private JSONArray buildDetail(List<TaxRow> rows, boolean groupByBp) throws JSONException {
    Map<String, List<TaxRow>> byTax = groupBy(rows, r -> r.taxId);
    JSONArray result = new JSONArray();
    for (Map.Entry<String, List<TaxRow>> entry : byTax.entrySet()) {
      List<TaxRow> taxRows = entry.getValue();
      TaxRow first = taxRows.get(0);
      JSONObject taxGroup = new JSONObject();
      taxGroup.put(PARAM_TAX_ID,  first.taxId);
      taxGroup.put(F_TAX_NAME,    first.taxName);
      taxGroup.put(F_TAX_BASE,    sum(taxRows, F_TAX_BASE));
      taxGroup.put(F_TAX_AMT,     sum(taxRows, F_TAX_AMT));
      taxGroup.put(F_TOTAL_AMT,   sum(taxRows, F_TOTAL_AMT));
      if (groupByBp) {
        taxGroup.put(F_BP_GROUPS, buildBpGroups(taxRows, false));
        taxGroup.put("docs",      new JSONArray());
      } else {
        taxGroup.put(F_BP_GROUPS, new JSONArray());
        taxGroup.put("docs",      buildDocRows(taxRows));
      }
      result.put(taxGroup);
    }
    return result;
  }

  /**
   * Builds per-BP groups for the detail section (forRate=false) or rate summary (forRate=true).
   * When forRate=true each group includes bpTaxId and a tax breakdown; otherwise doc rows.
   */
  private JSONArray buildBpGroups(List<TaxRow> rows, boolean forRate) throws JSONException {
    Map<String, List<TaxRow>> byBp = groupBy(rows, r -> r.bPartnerId);
    JSONArray groups = new JSONArray();
    for (Map.Entry<String, List<TaxRow>> entry : byBp.entrySet()) {
      List<TaxRow> bpRows = entry.getValue();
      TaxRow first = bpRows.get(0);
      JSONObject g = new JSONObject();
      g.put(PARAM_BP_ID,  first.bPartnerId);
      g.put(F_PARTNER,    first.bPartner);
      g.put(F_TAX_BASE,   sum(bpRows, F_TAX_BASE));
      g.put(F_TAX_AMT,    sum(bpRows, F_TAX_AMT));
      g.put(F_TOTAL_AMT,  sum(bpRows, F_TOTAL_AMT));
      if (forRate) {
        g.put("bpTaxId", first.bpTaxId != null ? first.bpTaxId : "");
        g.put(F_TAXES,   buildTaxSummaryArray(groupBy(bpRows, r -> r.taxId)));
      } else {
        g.put("docs", buildDocRows(bpRows));
      }
      groups.put(g);
    }
    return groups;
  }

  private static JSONArray buildDocRows(List<TaxRow> rows) throws JSONException {
    JSONArray docs = new JSONArray();
    for (TaxRow r : rows) {
      JSONObject doc = new JSONObject();
      doc.put("invoiceId", r.invoiceId);
      doc.put("docNo",     r.docNo);
      doc.put("docType",   r.docType);
      doc.put("docDate",   r.docDate);
      doc.put("acctDate",  r.acctDate);
      doc.put(F_PARTNER,   r.bPartner);
      doc.put("bpCountry", r.bpCountry);
      doc.put("bpRegion",  r.bpRegion);
      doc.put(F_TAX_BASE,  r.rounded(r.taxBaseAmt));
      doc.put(F_TAX_AMT,   r.rounded(r.taxAmt));
      doc.put(F_TOTAL_AMT, r.rounded(r.totalAmt));
      docs.put(doc);
    }
    return docs;
  }

  // -------------------------------------------------------------------------
  // Summary by Tax Category
  // -------------------------------------------------------------------------

  private JSONArray buildSummaryByCategory(List<TaxRow> rows) throws JSONException {
    Map<String, List<TaxRow>> byCategory = groupBy(rows, r -> r.taxCategoryId);
    JSONArray result = new JSONArray();
    for (Map.Entry<String, List<TaxRow>> catEntry : byCategory.entrySet()) {
      List<TaxRow> catRows = catEntry.getValue();
      TaxRow catFirst = catRows.get(0);
      JSONObject cat = new JSONObject();
      cat.put("taxCategoryId",   catFirst.taxCategoryId);
      cat.put("taxCategoryName", catFirst.taxCategoryName);
      cat.put(F_TAXES,           buildTaxSummaryArray(groupBy(catRows, r -> r.taxId)));
      result.put(cat);
    }
    return result;
  }

  // -------------------------------------------------------------------------
  // Summary by Tax Rate
  // -------------------------------------------------------------------------

  private JSONArray buildSummaryByRate(List<TaxRow> rows) throws JSONException {
    Map<BigDecimal, List<TaxRow>> byRate = new LinkedHashMap<>();
    for (TaxRow r : rows) {
      byRate.computeIfAbsent(r.rate, k -> new ArrayList<>()).add(r);
    }
    JSONArray result = new JSONArray();
    for (Map.Entry<BigDecimal, List<TaxRow>> rateEntry : byRate.entrySet()) {
      result.put(buildRateGroup(rateEntry.getKey(), rateEntry.getValue()));
    }
    return result;
  }

  private JSONObject buildRateGroup(BigDecimal rate, List<TaxRow> rateRows) throws JSONException {
    long totalBpCount = rateRows.stream().map(r -> r.bPartnerId).distinct().count();
    JSONObject rateGroup = new JSONObject();
    rateGroup.put(F_RATE,      rate);
    rateGroup.put(F_BP_GROUPS, buildBpGroups(rateRows, true));
    rateGroup.put(F_TAXES,     buildTaxSummaryArray(groupBy(rateRows, r -> r.taxId)));
    rateGroup.put(F_TAX_BASE,  sum(rateRows, F_TAX_BASE));
    rateGroup.put(F_TAX_AMT,   sum(rateRows, F_TAX_AMT));
    rateGroup.put(F_TOTAL_AMT, sum(rateRows, F_TOTAL_AMT));
    rateGroup.put(F_BP_COUNT,  totalBpCount);
    return rateGroup;
  }

  private JSONArray buildTaxSummaryArray(Map<String, List<TaxRow>> byTax) throws JSONException {
    JSONArray taxes = new JSONArray();
    for (Map.Entry<String, List<TaxRow>> taxEntry : byTax.entrySet()) {
      List<TaxRow> taxRows = taxEntry.getValue();
      TaxRow taxFirst = taxRows.get(0);
      long bpCount = taxRows.stream().map(r -> r.bPartnerId).distinct().count();
      JSONObject taxSummary = new JSONObject();
      taxSummary.put(PARAM_TAX_ID, taxFirst.taxId);
      taxSummary.put(F_TAX_NAME,   taxFirst.taxName);
      taxSummary.put(F_RATE,       taxFirst.rate);
      taxSummary.put(F_TAX_BASE,   sum(taxRows, F_TAX_BASE));
      taxSummary.put(F_TAX_AMT,    sum(taxRows, F_TAX_AMT));
      taxSummary.put(F_TOTAL_AMT,  sum(taxRows, F_TOTAL_AMT));
      taxSummary.put(F_BP_COUNT,   bpCount);
      taxes.put(taxSummary);
    }
    return taxes;
  }

  // -------------------------------------------------------------------------
  // Meta
  // -------------------------------------------------------------------------

  /**
   * The answer's {@code meta}: the parameters the report ran with. With the dynamic view on
   * ({@code dynamic}) {@code showDetails}, {@code groupByBp} and {@code bpNameType} are left out:
   * the view neither offers nor reads them (the contact is always the Razón Social).
   */
  private static JSONObject buildMeta(ReportParams p, boolean dynamic) throws JSONException {
    JSONObject meta = new JSONObject();
    meta.put(PARAM_DATE_FROM,    p.dateFrom);
    meta.put(PARAM_DATE_TO,      p.dateTo);
    meta.put(PARAM_DATE_TYPE,    p.dateType);
    meta.put(PARAM_TX_TYPE,      p.transactionType);
    if (!dynamic) {
      meta.put(PARAM_TAX_TYPE,   p.taxType);
    }
    // The currency every amount was converted to (the caller's, or the resolved default —
    // the org's general-ledger currency, else the client's), so a caller can tell which
    // money the figures are in without guessing from the symbol.
    meta.put(PARAM_CURRENCY_ID,  p.currencyId);
    meta.put("currencySymbol",   p.currencySymbol);
    if (!dynamic) {
      meta.put(PARAM_SHOW_DETAILS, p.showDetails);
      meta.put(PARAM_GROUP_BY_BP,  p.groupByBp);
      meta.put(PARAM_BP_NAME_TYPE, p.bpNameType);
    }
    return meta;
  }

  // -------------------------------------------------------------------------
  // Helpers
  // -------------------------------------------------------------------------

  @FunctionalInterface
  private interface RowKeyExtractor {
    String extract(TaxRow row);
  }

  private static Map<String, List<TaxRow>> groupBy(List<TaxRow> rows, RowKeyExtractor keyFn) {
    Map<String, List<TaxRow>> map = new LinkedHashMap<>();
    for (TaxRow r : rows) {
      map.computeIfAbsent(keyFn.extract(r), k -> new ArrayList<>()).add(r);
    }
    return map;
  }

  /**
   * Validates a request-supplied {@code orgId} before anything is resolved from it (ETP-5794).
   *
   * <p>The handler runs in admin mode, where a bare {@code OBDal.get} applies no client predicate.
   * The report SQL is scoped to the session client, so no rows leak, but the default currency
   * ({@link #resolveOrgAcctSchemaCurrency}) used to answer with another tenant's ledger currency,
   * and an empty report confirmed that the id existed. The org must therefore belong to the
   * caller's tenant ({@link TenantOwnership#loadOwned}) AND be one of the role's readable
   * organizations: {@code loadOwned} checks only the client for an {@code Organization}, and the
   * report SQL binds {@code ad_org_id} straight from the request. A foreign, unreadable or unknown
   * org all answer the same {@code organization_not_resolved} 400 as the other report handlers
   * (ETP-5793). Only an omitted/empty {@code orgId} skips the check: it keeps defaulting to the
   * session organization, {@code "0"} included. An explicit {@code "0"} is checked and passes,
   * because client {@code 0} and org {@code 0} are always readable.
   *
   * @param orgId the raw {@code orgId} of the request body, {@code ""} when omitted
   * @return the error response, or {@code null} when {@code orgId} is usable
   */
  static NeoResponse validateRequestedOrgId(String orgId) {
    if (orgId.isEmpty()) {
      return null;
    }
    if (TenantOwnership.loadOwned(Organization.class, orgId) == null || !isReadableOrg(orgId)) {
      return AbstractSqlReportHandler.actionableError(400, "organization_not_resolved",
          "Could not resolve organization " + orgId + " for the tax report.",
          "Pass a valid orgId (a C_Organization id readable by your role), or omit it to use "
              + "the session's current organization.");
    }
    return null;
  }

  /** True when {@code orgId} is one of the role's readable organizations (fails closed). */
  private static boolean isReadableOrg(String orgId) {
    OBContext context = OBContext.getOBContext();
    String[] readable = context != null ? context.getReadableOrganizations() : null;
    return readable != null && Arrays.asList(readable).contains(orgId);
  }

  private static String resolveOrgId(JSONObject body) {
    String orgId = body.optString(PARAM_ORG_ID, "");
    if (orgId.isEmpty()) {
      orgId = OBContext.getOBContext().getCurrentOrganization().getId();
    }
    return orgId;
  }

  /**
   * Converts an amount column from the invoice's own currency to the report's target currency
   * WITHOUT rounding (ETP-6618): the exact {@code amount * rate}, so the aggregates can be rounded
   * once. Same rate as {@code C_CURRENCY_CONVERT_RATE} (see the comment above
   * {@link #buildConversionClauses}), same shortcuts: a NULL or zero amount, or an invoice already
   * in the target currency, is returned untouched and looks up no rate.
   *
   * <p>Reads {@code cv.cur_to} and {@code cv.client_id} from the derived table of
   * {@link #buildConversionClauses} and the document rate from {@code crd}; emits no placeholder.
   *
   * @param amountExpr column holding the amount in the document's currency
   * @param dateColumn date the exchange rate is looked up at — the report's own date
   *                   column, so it follows the "Date Type" filter just like Classic
   */
  private static String currencyConvert(String amountExpr, String dateColumn) {
    return "CASE WHEN COALESCE(" + amountExpr + ", 0) = 0 OR i.c_currency_id = cv.cur_to "
        + "THEN " + amountExpr + " "
        + "ELSE " + amountExpr + " * COALESCE(crd.rate, "
        + "C_CURRENCY_RATE(i.c_currency_id, cv.cur_to, " + dateColumn
        + ", NULL, cv.client_id, '0')) END";
  }

  /**
   * The currency amounts are converted to when the caller does not pick one.
   *
   * <p>The report is org-scoped ({@code p.orgId}, defaulting to the session organization — see
   * {@link #resolveOrgId}), so the default must follow that organization's own accounting, not
   * just the client's base currency: a multi-org tenant can have an org whose general ledger is
   * booked in a different currency than {@code AD_Client.C_Currency_ID}. Precedence:
   * <ol>
   *   <li>the organization's general-ledger / accounting-schema currency
   *       ({@link #resolveOrgAcctSchemaCurrency});</li>
   *   <li>the session client's own currency ({@code AD_Client.C_Currency_ID});</li>
   *   <li>{@code ""} — only the System client (or an org/client combination with neither)
   *       reaches this, in which case amounts stay in each document's own currency,
   *       unconverted.</li>
   * </ol>
   *
   * @param orgId the organization the report is scoped to
   * @return the resolved currency's id, or {@code ""} when neither the org nor the client has one
   */
  private String resolveDefaultCurrencyId(String orgId) {
    Currency orgCurrency = resolveOrgAcctSchemaCurrency(orgId);
    if (orgCurrency != null) {
      return orgCurrency.getId();
    }
    try {
      OBContext.setAdminMode(true);
      Client client = OBContext.getOBContext().getCurrentClient();
      Currency clientCurrency = client != null ? client.getCurrency() : null;
      return clientCurrency != null ? clientCurrency.getId() : "";
    } catch (Exception e) {
      log.warn("Could not resolve the client's default currency for the tax report", e);
      return "";
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * Resolves {@code orgId}'s accounting-schema currency — the organization's own general-ledger
   * currency, tried before falling back to the client's.
   *
   * <p>Duplicates (rather than shares) {@code AgingReportHandler#resolveAcctSchemaForOrg}'s exact
   * precedence (ETP-4918): {@code Organization.getGeneralLedger()} first — a plain FK dereference
   * — falling back to the first active {@code OrganizationAcctSchema} link when the FK carries no
   * currency. Not extracted into a shared helper because Aging's equivalent method is exercised by
   * reflection-based whitebox tests ({@code AgingReportHandlerTest}) that must stay untouched; see
   * {@code AgingReportHandler#resolveAcctSchemaForOrg}'s own javadoc for the full rationale.
   *
   * @param orgId the organization to resolve, or {@code null}/empty for none
   * @return the resolved currency, or {@code null} when the org has none, cannot be resolved, or
   *     the lookup itself fails (logged and swallowed — this is a best-effort default, not a hard
   *     requirement, so a lookup failure falls through to the client's currency instead of failing
   *     the whole report)
   */
  private static Currency resolveOrgAcctSchemaCurrency(String orgId) {
    if (orgId == null || orgId.isEmpty()) {
      return null;
    }
    try {
      OBContext.setAdminMode(true);
      Organization org = TenantOwnership.loadOwned(Organization.class, orgId);
      if (org == null) {
        return null;
      }
      AcctSchema ledger = org.getGeneralLedger();
      if (ledger != null && ledger.getCurrency() != null) {
        return ledger.getCurrency();
      }
      AcctSchema schema = OBDal.getInstance()
          .createQuery(AcctSchema.class,
              // HQL passes a bare `this` through as-is and PostgreSQL rejects it (ETP-5794).
              "as s where exists (from OrganizationAcctSchema oas where oas.accountingSchema = s"
                  + " and oas.organization.id = :" + PARAM_ORG_ID + " and oas.active = true)"
                  // Deterministic pick when an org is linked to several schemas; same order
                  // as AgingReportHandler and ReportSelectorsServlet so all three agree.
                  + " and s.active = true order by s.id")
          .setNamedParameter(PARAM_ORG_ID, orgId)
          .setMaxResult(1)
          .uniqueResult();
      return schema != null ? schema.getCurrency() : null;
    } catch (Exception e) {
      log.warn("Could not resolve the org's accounting-schema currency for the tax report "
          + "(org {})", orgId, e);
      return null;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private String resolveCurrencySymbol(String currencyId) {
    if (currencyId.isEmpty()) {
      return "";
    }
    try {
      OBContext.setAdminMode(true);
      // tenant-ok: C_Currency is system reference data (client 0), shared by every tenant
      Currency cur = OBDal.getInstance().get(Currency.class, currencyId);
      return cur != null ? cur.getSymbol() : "";
    } catch (Exception e) {
      log.warn("Could not resolve currency symbol for id {}", currencyId, e);
      return "";
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private static BigDecimal sum(List<TaxRow> rows, String field) {
    BigDecimal total = BigDecimal.ZERO;
    for (TaxRow r : rows) {
      BigDecimal val;
      switch (field) {
        case F_TAX_BASE: val = r.taxBaseAmt; break;
        case F_TAX_AMT:  val = r.taxAmt;     break;
        case F_TOTAL_AMT:val = r.totalAmt;   break;
        default:         val = BigDecimal.ZERO;
      }
      total = total.add(val);
    }
    // ETP-6618: the rows hold the exact converted amounts; the aggregate is rounded ONCE here.
    // Every row of one report shares the same scale, so it is read from the first row.
    return rows.isEmpty() ? total : TaxRow.roundOnce(total, rows.get(0).scale);
  }

  private static BigDecimal nullSafe(BigDecimal v) {
    return v != null ? v : BigDecimal.ZERO;
  }

  // -------------------------------------------------------------------------
  // Inner classes
  // -------------------------------------------------------------------------

  private static class ReportParams {
    String  dateFrom;
    String  dateTo;
    String  dateType;
    String  transactionType;
    String  taxType;
    String  taxId;
    String  bPartnerRaw;
    boolean showDetails;
    boolean groupByBp;
    String  bpNameType;
    String  orgId;
    String  currencyId;
    String  currencySymbol;

    /**
     * The SQL predicate of {@code taxType}: 'withholding' keeps the taxes flagged
     * {@code istaxundeductable}, anything else the rest. Kept as it has always been (ETP-6618 open
     * question with QA: real withholdings such as IRPF are {@code iswithholdingtax}, not
     * {@code istaxundeductable}); isolated here so that, if it changes, it changes in one line.
     *
     * @return the {@code AND ...} fragment, with a trailing space
     */
    String taxTypePredicate() {
      if ("withholding".equals(taxType)) {
        return "  AND t.istaxundeductable = 'Y' ";
      }
      return "  AND (t.istaxundeductable IS NULL OR t.istaxundeductable = 'N') ";
    }
    /**
     * Drops what only the classic answer reads (ETP-6618, {@code dynamic-tax-report} on): the
     * single {@code taxId} filter, the detail and per-contact sections, and the contact name
     * choice, which becomes {@code bpNameType}. A caller that still sends them gets the dynamic
     * answer as if it had not.
     *
     * @param bpNameType the contact name column the dynamic view always shows
     */
    void ignoreClassicOnlyInputs(String bpNameType) {
      this.taxId = "";
      this.showDetails = false;
      this.groupByBp = false;
      this.bpNameType = bpNameType;
    }
  }

  /** The query's rows per side, and which sides the transaction type asked for. */
  private static final class SideRows {
    boolean      includePurchase;
    boolean      includeSales;
    List<TaxRow> purchase = new ArrayList<>();
    List<TaxRow> sales    = new ArrayList<>();

    /** Keeps only the rows the dynamic view's filters and search keep (ETP-6618). */
    void keep(TaxReportView.Options view) {
      purchase = TaxReportView.filter(purchase, view);
      sales    = TaxReportView.filter(sales, view);
    }
  }

  /** One invoice x tax row of the query; package-private so {@link TaxReportView} reads it. */
  static final class TaxRow {
    String     taxId;
    String     taxName;
    BigDecimal rate;
    String     taxCategoryId;
    String     taxCategoryName;
    String     bPartnerId;
    String     bPartner;
    String     bpTaxId;
    String     bpCountry;
    String     bpRegion;
    String     invoiceId;
    String     docNo;
    String     docType;
    String     docBaseType;
    String     docIsRectificative;
    String     docDate;
    String     acctDate;
    /** Exact converted amounts (ETP-6618): never rounded per row; see {@link #rounded}. */
    BigDecimal taxBaseAmt;
    BigDecimal taxAmt;
    BigDecimal totalAmt;
    /** Decimals the amounts are shown / totalled at: the target currency's, or no rounding. */
    int        scale = NO_ROUNDING;

    /** {@link #scale} of a report with no target currency: amounts are left as they are. */
    static final int NO_ROUNDING = Integer.MAX_VALUE;

    /**
     * {@code v} rounded to the report currency's precision, HALF_UP. An amount with no more
     * decimals than that precision is left exactly as it is; anything beyond is rounded once,
     * whether or not it was converted. Every total is
     * {@code roundOnce(sum of the exact amounts)}; a detail row is shown with this too.
     *
     * @param v the exact amount, or {@code null}
     * @param scale decimals to round to, or {@link #NO_ROUNDING}
     * @return the rounded amount, {@code null} when {@code v} is
     */
    static BigDecimal roundOnce(BigDecimal v, int scale) {
      return v != null && v.scale() > scale ? v.setScale(scale, RoundingMode.HALF_UP) : v;
    }

    /** This row's amount {@code v} as shown: see {@link #roundOnce}. */
    BigDecimal rounded(BigDecimal v) {
      return roundOnce(v, scale);
    }
  }
}
