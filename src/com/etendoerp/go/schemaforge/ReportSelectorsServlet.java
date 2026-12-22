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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.commons.lang3.StringUtils;
import org.apache.http.entity.ContentType;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.query.NativeQuery;
import org.openbravo.base.HttpBaseServlet;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.Role;

import com.etendoerp.go.auth.EnvironmentAuthOutcome;
import com.etendoerp.go.auth.SurfacePolicy;
import com.etendoerp.go.common.CorsUtils;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.go.schemaforge.util.ReportAccessCatalog;

/**
 * Report Selectors Servlet.
 *
 * Mapped to /sws/report-selectors/* via AD_MODEL_OBJECT registration.
 * Provides searchable selector data for report parameter inputs (currency,
 * bpartner, bpartner-customer, bpartner-vendor, product, product-all, product-stockable, warehouse, org, account, acctschema, year, tax, tax-category,
 * project).
 *
 * URL:
 *   GET /sws/report-selectors/{type}?q=&limit=20&offset=0
 *
 * Access (ETP-6786): 403 unless the role can open a report that uses the selector
 * ({@link ReportAccessCatalog#SELECTOR_REPORTS}); a user without a role gets 403 on all of them.
 *
 * Optional query params (type-specific):
 *   selectedOrgId         — filter warehouse/product/year by org
 *   selectedAcctSchemaId  — filter account by accounting schema
 *   warehouseIds          — comma-separated warehouse IDs to filter product stock (not product-all)
 *   categoryIds           — comma-separated product category IDs to filter products (ETP-6417)
 *   roleOrgIds            — comma-separated org IDs accessible to the role
 *   ids                   — comma-separated record IDs (bpartner, bpartner-customer, bpartner-vendor, product, product-all,
 *                           product-stockable,
 *                           warehouse, product-category, tax, tax-category): resolves exactly those
 *                           rows (same client/role scoping as the list), ignoring q and paging; used
 *                           to label a selection restored from a link. A blank or invalid list
 *                           returns no rows, never the whole selector; ids beyond 100 are silently dropped; other
 *                           selector types answer 400 (ETP-6239)
 *
 * Response:
 *   { "items": [ { "id": "...", "name": "...", "label": "..." } ],
 *     "totalCount": N, "hasMore": true/false }
 */
public class ReportSelectorsServlet extends HttpBaseServlet {

  private static final Logger log = LogManager.getLogger(ReportSelectorsServlet.class);

  /** The label of this surface in the commercial-access guard's log line (ETP-5047). */
  static final String ENTRY_POINT = "report-selectors";
  private static final String ACCESS_DENIED = "The role has no access to this selector";
  private static final int DEFAULT_LIMIT = 20;
  private static final int MAX_LIMIT = 1000;
  private static final String ORDER_BY_NAME = "ORDER BY name";
  private static final String SQL_AND = " AND ";
  private static final String PARAM_SEARCH = "search";
  private static final String PARAM_CLIENT_ID = "clientId";
  private static final String PARAM_SELECTED_ORG_ID = "selectedOrgId";
  private static final String PARAM_SELECTED_ACCT_SCHEMA_ID = "selectedAcctSchemaId";
  private static final String PARAM_WAREHOUSE_IDS = "warehouseIds";
  private static final String PARAM_CATEGORY_IDS = "categoryIds";
  private static final String PARAM_ROLE_ORG_IDS = "roleOrgIds";
  private static final String PARAM_IDS = "ids";
  /** The `ids` lookup is capped: a label lookup, not a bulk read. */
  private static final int MAX_IDS = 100;
  /** Selectors that answer `ids`; any other one refuses it rather than ignore it and list everything. */
  private static final Set<String> IDS_LOOKUP_TYPES = Set.of("bpartner", "bpartner-customer",
      "bpartner-vendor", "product", "product-all", "product-stockable", "warehouse", "product-category", "tax",
      "tax-category");
  private static final String ACTIVE_CLIENT_NAME_SEARCH = " AND ad_client_id = :"
      + PARAM_CLIENT_ID + " AND name ILIKE :" + PARAM_SEARCH;
  /**
   * ETP-6618: taxes and tax categories are mostly System records (client '0') every client uses, so
   * their selectors read the client's own rows and System's. Only active rows are listed, as every
   * other selector; an {@code ids} lookup still resolves an inactive one (a restored selection).
   */
  private static final String CLIENT_OR_SYSTEM_NAME_SEARCH = " ad_client_id IN (:"
      + PARAM_CLIENT_ID + ", '0') AND name ILIKE :" + PARAM_SEARCH;
  /** The unique last sort key of every paged selector query: its {@code id} output column. */
  private static final String ORDER_BY_ID_TIE_BREAK = ", id";
  /**
   * ETP-6618: the extra item key of the {@code bpartner} selector, what tells two contacts with the
   * same name apart: the tax id (CIF / NIF), else the search key.
   */
  private static final String[] BPARTNER_EXTRA_KEYS = { "identifier" };

  // ---------------------------------------------------------------------------
  // Value objects
  // ---------------------------------------------------------------------------

  /** Groups all filter parameters for a selector request. */
  private final class SelectorRequest {
    final String q;
    final int limit;
    final int offset;
    final String clientId;
    final String selectedOrgId;
    final String selectedAcctSchemaId;
    final List<String> warehouseIds;
    final List<String> categoryIds;
    final List<String> roleOrgIds;
    /** True when the request carries `ids` at all: then only those rows may come back, even if none is valid. */
    final boolean idsRequested;
    final List<String> ids;

    SelectorRequest(HttpServletRequest request, String clientId) {
      this.idsRequested = request.getParameter(PARAM_IDS) != null;
      this.ids = parseSafeIdList(request.getParameter(PARAM_IDS)).stream().limit(MAX_IDS)
          .collect(Collectors.toList());
      this.q = idsRequested ? "" : StringUtils.trimToEmpty(request.getParameter("q"));
      // An id lookup is not paged: at most one row per id.
      this.limit = idsRequested ? Math.max(1, ids.size())
          : parseIntParam(request.getParameter("limit"), DEFAULT_LIMIT, 1, MAX_LIMIT);
      this.offset = idsRequested ? 0
          : parseIntParam(request.getParameter("offset"), 0, 0, Integer.MAX_VALUE);
      this.clientId = clientId;
      this.selectedOrgId = safeId(request.getParameter(PARAM_SELECTED_ORG_ID));
      this.selectedAcctSchemaId = safeId(request.getParameter(PARAM_SELECTED_ACCT_SCHEMA_ID));
      this.warehouseIds = parseSafeIdList(request.getParameter(PARAM_WAREHOUSE_IDS));
      this.categoryIds = parseSafeIdList(request.getParameter(PARAM_CATEGORY_IDS));
      this.roleOrgIds = readableOrganizationIds();
    }

    private List<String> parseSafeIdList(String param) {
      if (StringUtils.isBlank(param)) return List.of();
      return Arrays.stream(param.split(","))
          .map(String::trim)
          .map(ReportSelectorsServlet.this::safeId)
          .filter(Objects::nonNull)
          .collect(Collectors.toList());
    }

    private List<String> readableOrganizationIds() {
      return Arrays.stream(OBContext.getOBContext().getReadableOrganizations())
          .map(ReportSelectorsServlet.this::safeId)
          .filter(Objects::nonNull)
          .collect(Collectors.toList());
    }

    private int parseIntParam(String value, int defaultVal, int min, int max) {
      if (StringUtils.isBlank(value)) return defaultVal;
      try {
        return Math.max(min, Math.min(max, Integer.parseInt(value.trim())));
      } catch (NumberFormatException e) {
        return defaultVal;
      }
    }
  }

  /** Holds the SQL parts produced by a query builder method. */
  private static final class SelectorQuery {
    final String select;
    final StringBuilder fromWhere;
    final String orderBy;
    /**
     * When true, :clientId must be bound on the data query.
     * If :clientId also appears in fromWhere it is bound on the count query too;
     * if it only appears in orderBy it is bound on the data query only.
     */
    final boolean bindClient;
    /** JSON keys for the columns after id/name/label, in SELECT order. */
    final String[] extraKeys;

    SelectorQuery(String select, StringBuilder fromWhere, String orderBy, boolean bindClient) {
      this(select, fromWhere, orderBy, bindClient, NO_EXTRA_KEYS);
    }

    SelectorQuery(String select, StringBuilder fromWhere, String orderBy, boolean bindClient,
        String[] extraKeys) {
      this.select = select;
      this.fromWhere = fromWhere;
      this.orderBy = orderBy;
      this.bindClient = bindClient;
      this.extraKeys = extraKeys;
    }
  }

  private static final String[] NO_EXTRA_KEYS = new String[0];

  // ---------------------------------------------------------------------------
  // HTTP entry points
  // ---------------------------------------------------------------------------

  @Override
  public void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
    CorsUtils.apply(request, response, "GET, OPTIONS", "Authorization, Content-Type", null, false);

    // ETP-5455 — report selectors list environment data (partners, products, accounts...), so
    // they get NEO's commercial-access check; and the shared pipeline accepts the cookie session
    // the SPA sends, which the old bearer-only decode answered with 401 (logging the user out).
    EnvironmentAuthOutcome outcome =
        NeoServletSupport.authenticate(request, SurfacePolicy.NEO_DATA, ENTRY_POINT);
    if (!outcome.isAuthenticated()) {
      if (outcome.getAccessDenial() != null) {
        // ETP-5047 — the commercial refusal answers with the shared guard body, as NEO does. The
        // guard already logged it, so no WARN here: that line is for refusals it did not decide.
        outcome.getAccessDenial().writeTo(response);
      } else {
        log.warn("Refused ReportSelectors request ({}): {}", outcome.getHttpStatus(),
            outcome.getMessage());
        sendError(response, outcome.getHttpStatus(), outcome.getMessage());
      }
      return;
    }

    String pathInfo = request.getPathInfo();
    if (pathInfo == null || pathInfo.equals("/")) {
      sendError(response, HttpServletResponse.SC_BAD_REQUEST, "Selector type is required");
      return;
    }
    String type = pathInfo.replaceFirst("^/", "").split("/")[0];
    if (StringUtils.isBlank(type)) {
      sendError(response, HttpServletResponse.SC_BAD_REQUEST, "Selector type is required");
      return;
    }

    // ETP-6786 — the role of this request, captured before admin mode. No role, no selector.
    Role role = NeoAccessHelper.resolveCurrentRole();
    if (role == null) {
      sendError(response, HttpServletResponse.SC_FORBIDDEN, ACCESS_DENIED);
      return;
    }

    String clientId = OBContext.getOBContext().getCurrentClient().getId();
    SelectorRequest req = new SelectorRequest(request, clientId);

    try {
      OBContext.setAdminMode();
      // A type with no report mapping is never queried, so a new selector cannot be left open.
      if (!ReportAccessCatalog.SELECTOR_REPORTS.containsKey(type)) {
        throw new IllegalArgumentException("Unknown selector type: " + type);
      }
      if (!ReportAccessCatalog.readableSelectors(ReportAccessCatalog.resolveCallerTierMap(role))
          .contains(type)) {
        sendError(response, HttpServletResponse.SC_FORBIDDEN, ACCESS_DENIED);
        return;
      }
      JSONObject result = executeSelector(type, req);
      response.setStatus(HttpServletResponse.SC_OK);
      response.setContentType(ContentType.APPLICATION_JSON.getMimeType());
      response.setCharacterEncoding(StandardCharsets.UTF_8.name());
      response.getWriter().write(result.toString());
    } catch (IllegalArgumentException e) {
      sendError(response, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
    } catch (Exception e) {
      log.error("Error in ReportSelectorsServlet for type '{}': {}", type, e.getMessage(), e);
      sendError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
          "An internal error occurred while processing the selector request.");
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  @Override
  public void doOptions(HttpServletRequest request, HttpServletResponse response) throws IOException {
    CorsUtils.apply(request, response, "GET, OPTIONS", "Authorization, Content-Type", null, false);
    response.setStatus(HttpServletResponse.SC_NO_CONTENT);
  }

  // ---------------------------------------------------------------------------
  // Selector execution
  // ---------------------------------------------------------------------------

  @SuppressWarnings({"unchecked", "rawtypes"})
  private JSONObject executeSelector(String type, SelectorRequest req) throws JSONException {
    SelectorQuery sq = buildQuery(type, req);
    if (req.idsRequested && req.ids.isEmpty()) {
      // A blank or invalid `ids` list resolves nothing: it must never fall back to the whole selector.
      return new JSONObject().put("items", new JSONArray()).put("totalCount", 0).put("hasMore", false);
    }

    String fromWhereStr = sq.fromWhere.toString();
    String countSql = "SELECT COUNT(*) " + fromWhereStr;
    // ETP-6618: the data query is paged (LIMIT / OFFSET below), so its order must be total: rows
    // tied on every sort key (two taxes with the same name) would otherwise land on two pages or
    // on none. Every selector answers its key as `id` (output column), so it is the last key.
    String dataSql  = sq.select + " " + fromWhereStr + " " + sq.orderBy + ORDER_BY_ID_TIE_BREAK;

    NativeQuery countQuery = OBDal.getInstance().getSession().createNativeQuery(countSql);
    NativeQuery dataQuery  = OBDal.getInstance().getSession().createNativeQuery(dataSql);

    bindSearchParameter(countQuery, dataQuery, req.q);
    bindClientParameter(countQuery, dataQuery, fromWhereStr, sq.bindClient, req.clientId);
    // ETP-5483: checked against countSql/dataSql (not just fromWhereStr) so a selector's
    // ORDER BY can also reference an optional named parameter — e.g. buildCurrencyQuery's
    // org-currency-first ordering, which has no WHERE-clause use for :selectedOrgId at all.
    // Binding a name Hibernate never sees in that query's own SQL throws, so each query is
    // checked independently rather than assuming both share every placeholder.
    bindOptionalParameter(countQuery, dataQuery, countSql, dataSql, PARAM_SELECTED_ORG_ID,
        req.selectedOrgId);
    bindOptionalParameter(countQuery, dataQuery, countSql, dataSql, PARAM_SELECTED_ACCT_SCHEMA_ID,
        req.selectedAcctSchemaId);
    bindOptionalListParameter(countQuery, dataQuery, countSql, dataSql, PARAM_WAREHOUSE_IDS,
        req.warehouseIds);
    bindOptionalListParameter(countQuery, dataQuery, countSql, dataSql, PARAM_CATEGORY_IDS,
        req.categoryIds);
    bindOptionalListParameter(countQuery, dataQuery, countSql, dataSql, PARAM_ROLE_ORG_IDS,
        req.roleOrgIds);
    bindOptionalListParameter(countQuery, dataQuery, countSql, dataSql, PARAM_IDS, req.ids);

    Number countResult = (Number) countQuery.uniqueResult();
    int totalCount = countResult != null ? countResult.intValue() : 0;

    dataQuery.setMaxResults(req.limit);
    dataQuery.setFirstResult(req.offset);
    List<Object[]> rows = dataQuery.list();

    JSONArray items = toJsonItems(rows, sq.extraKeys);

    JSONObject result = new JSONObject();
    result.put("items", items);
    result.put("totalCount", totalCount);
    result.put("hasMore", req.offset + rows.size() < totalCount);
    return result;
  }

  // ---------------------------------------------------------------------------
  // Query builders — one method per selector type
  // ---------------------------------------------------------------------------

  private SelectorQuery buildQuery(String type, SelectorRequest req) {
    if (req.idsRequested && !IDS_LOOKUP_TYPES.contains(type)) {
      throw new IllegalArgumentException("ids is not supported for selector: " + type);
    }
    switch (type) {
      case "bpartner":   return buildBpartnerQuery(req, null);
      case "bpartner-customer": return buildBpartnerQuery(req, "iscustomer");
      case "bpartner-vendor":   return buildBpartnerQuery(req, "isvendor");
      case "product":    return buildProductQuery(req, true);
      case "product-all": return buildProductQuery(req, false);
      case "product-stockable": return buildStockableProductQuery(req);
      case "warehouse":  return buildWarehouseQuery(req);
      case "product-category": return buildProductCategoryQuery(req);
      case "project":    return buildProjectQuery();
      case "costcenter": return buildCostcenterQuery();
      case "org":        return buildOrgQuery();
      case "account":    return buildAccountQuery(req);
      case "accounting":
      case "acctschema": return buildAcctschemaQuery();
      case "year":       return buildYearQuery(req);
      case "currency":   return buildCurrencyQuery(req);
      case "tax":        return buildTaxQuery(req);
      case "tax-category": return buildTaxCategoryQuery(req);
      default: throw new IllegalArgumentException("Unknown selector type: " + type);
    }
  }

  /**
   * Role predicate for the contact pickers of the aging reports: the partners flagged with the role
   * ({@code iscustomer} / {@code isvendor}) PLUS any partner that still has an open document on
   * that side, so a contact that was un-flagged after invoicing (but still shows in the aging
   * report) can be picked. "Open" matches what the report counts: a payment schedule of a
   * non-voided, processed invoice of that side ({@code issotrx} 'Y' receivable / 'N' payable) with
   * {@code outstandingamt <> 0}. Unapplied credits are deliberately not considered (heavy query;
   * a credit-only partner stays reachable through its flag). Everything here is a fixed literal
   * chosen by {@link #buildQuery}, never user input.
   *
   * @param roleFlagColumn {@code iscustomer} or {@code isvendor}
   * @param issotrx 'Y' for the receivable side, 'N' for the payable side
   */
  private static String bpartnerRolePredicate(String roleFlagColumn, char issotrx) {
    return " AND (" + roleFlagColumn + "='Y' OR EXISTS (SELECT 1 FROM c_invoice i"
        + " JOIN fin_payment_schedule ps ON ps.c_invoice_id = i.c_invoice_id"
        + " WHERE i.c_bpartner_id = c_bpartner.c_bpartner_id AND i.ad_client_id = c_bpartner.ad_client_id"
        + " AND i.issotrx='" + issotrx + "' AND i.processed='Y' AND i.docstatus <> 'VO'"
        + " AND ps.outstandingamt <> 0))";
  }

  /**
   * @param roleFlagColumn null for every active partner ("bpartner"), or the c_bpartner Y/N flag
   *     column ("iscustomer" or "isvendor") that narrows the list to that role's partners plus those
   *     with open documents on that side (see {@link #bpartnerRolePredicate}). Like the active
   *     predicate, it only applies to the picker list: an `ids` lookup labels a restored
   *     selection, so a partner that has since lost the flag must still resolve.
   */
  private SelectorQuery buildBpartnerQuery(SelectorRequest req, String roleFlagColumn) {
    StringBuilder fromWhere = new StringBuilder("FROM c_bpartner WHERE " + activePredicate(req)
        + ACTIVE_CLIENT_NAME_SEARCH);
    if (roleFlagColumn != null && !req.idsRequested) {
      fromWhere.append(bpartnerRolePredicate(roleFlagColumn, "iscustomer".equals(roleFlagColumn) ? 'Y' : 'N'));
    }
    appendIdsFilter(fromWhere, "c_bpartner_id", req);
    return new SelectorQuery(
        "SELECT c_bpartner_id AS id, name, name AS label,"
            + " NULLIF(taxid, '') AS identifier",
        fromWhere, ORDER_BY_NAME, true, BPARTNER_EXTRA_KEYS);
  }

  /** An `ids` lookup labels a restored selection, so a since-deactivated record must still resolve. */
  private static String activePredicate(SelectorRequest req) {
    return req.idsRequested ? "1=1" : "isactive='Y'";
  }

  /** `ids` narrows the rows the normal scoping already allows (a foreign id never resolves). */
  private void appendIdsFilter(StringBuilder fromWhere, String pkColumn, SelectorRequest req) {
    if (req.idsRequested && !req.ids.isEmpty()) {
      fromWhere.append(SQL_AND).append(pkColumn).append(" IN (:").append(PARAM_IDS).append(")");
    }
  }

  /**
   * @param stockScoped true for "product" (only products with stock, for stock reports); false for
   *     "product-all" (every product incl. services, scoped by the product's own org).
   */
  private SelectorQuery buildProductQuery(SelectorRequest req, boolean stockScoped) {
    StringBuilder fromWhere = new StringBuilder(productBaseWhere(req));
    if (stockScoped) {
      for (String clause : stockHistoryClauses(req)) {
        fromWhere.append(SQL_AND).append(clause);
      }
    } else if (!req.roleOrgIds.isEmpty()) {
      fromWhere.append(" AND m_product.ad_org_id IN (:roleOrgIds)");
    }
    appendProductCategoryAndIds(fromWhere, req);
    return productSelectorQuery(fromWhere);
  }

  /**
   * ETP-6711: "product-stockable" lists the products the Stock report can show: every active
   * stockable product (isstocked = 'Y' and producttype = 'I', the criterion GO uses for stock) of the
   * client, scoped by the product's own org, PLUS every product the "product" selector already offers
   * (stock rows in scope), so no product pickable before stops being pickable. The org scope binds
   * the stockable branch only, as the "product" selector scopes its stock branch by the locator.
   */
  private SelectorQuery buildStockableProductQuery(SelectorRequest req) {
    StringBuilder fromWhere = new StringBuilder(productBaseWhere(req));
    StringBuilder stockable = new StringBuilder(
        "(m_product.isstocked = 'Y' AND m_product.producttype = 'I'");
    if (!req.roleOrgIds.isEmpty()) {
      stockable.append(" AND m_product.ad_org_id IN (:roleOrgIds)");
    }
    if (req.selectedOrgId != null) {
      stockable.append(" AND (ad_isorgincluded(m_product.ad_org_id, :selectedOrgId, m_product.ad_client_id) <> -1"
          + " OR ad_isorgincluded(:selectedOrgId, m_product.ad_org_id, m_product.ad_client_id) <> -1)");
    }
    stockable.append(")");
    List<String> history = stockHistoryClauses(req);
    String historyBranch = history.isEmpty()
        ? "EXISTS (SELECT 1 FROM m_storage_detail sd WHERE sd.m_product_id = m_product.m_product_id)"
        : "(" + String.join(SQL_AND, history) + ")";
    fromWhere.append(" AND (").append(stockable).append(" OR ").append(historyBranch).append(")");
    appendProductCategoryAndIds(fromWhere, req);
    return productSelectorQuery(fromWhere);
  }

  private static String productBaseWhere(SelectorRequest req) {
    // ETP-4967: excludes products classified under a category flagged
    // EM_Etgo_IsSystemCategory='Y' (e.g. ETGO_DTO, category "Discounts") — same exclusion as
    // every other product selector in the app, applied directly in SQL since this servlet builds
    // its own queries independently of NeoSelectorService.
    return "FROM m_product WHERE " + activePredicate(req) + " AND ad_client_id = :clientId"
        + " AND (name ILIKE :search OR value ILIKE :search)"
        + " AND NOT EXISTS (SELECT 1 FROM m_product_category mpc"
        + " WHERE mpc.m_product_category_id = m_product.m_product_category_id"
        + " AND mpc.em_etgo_issystemcategory = 'Y')";
  }

  /**
   * The "has stock rows in scope" conditions of the "product" selector, one EXISTS per active
   * scope filter (warehouses, selected org, role orgs); empty when the request carries none.
   */
  private static List<String> stockHistoryClauses(SelectorRequest req) {
    List<String> clauses = new ArrayList<>();
    if (!req.warehouseIds.isEmpty()) {
      clauses.add("EXISTS (SELECT 1 FROM m_storage_detail sd"
          + " JOIN m_locator l ON l.m_locator_id = sd.m_locator_id"
          + " WHERE sd.m_product_id = m_product.m_product_id"
          + " AND l.m_warehouse_id IN (:warehouseIds))");
    }
    // ETP-6417: the natural tree of the selected org (its descendants AND its parents, org '0' included), as the stock
    // report itself scopes it: onboarding warehouses and their locators live in '0', so descendants alone matched nothing.
    if (req.selectedOrgId != null) {
      clauses.add("EXISTS (SELECT 1 FROM m_storage_detail sd"
          + " JOIN m_locator l ON l.m_locator_id = sd.m_locator_id"
          + " WHERE sd.m_product_id = m_product.m_product_id"
          + " AND (ad_isorgincluded(l.ad_org_id, :selectedOrgId, m_product.ad_client_id) <> -1"
          + " OR ad_isorgincluded(:selectedOrgId, l.ad_org_id, m_product.ad_client_id) <> -1))");
    }
    if (!req.roleOrgIds.isEmpty()) {
      clauses.add("EXISTS (SELECT 1 FROM m_storage_detail sd"
          + " JOIN m_locator l ON l.m_locator_id = sd.m_locator_id"
          + " WHERE sd.m_product_id = m_product.m_product_id"
          + " AND l.ad_org_id IN (:roleOrgIds))");
    }
    return clauses;
  }

  private void appendProductCategoryAndIds(StringBuilder fromWhere, SelectorRequest req) {
    // ETP-6417: the Stock report narrows its product picker to the categories chosen in its scope.
    if (!req.categoryIds.isEmpty()) {
      fromWhere.append(" AND m_product.m_product_category_id IN (:" + PARAM_CATEGORY_IDS + ")");
    }
    appendIdsFilter(fromWhere, "m_product_id", req);
  }

  private static SelectorQuery productSelectorQuery(StringBuilder fromWhere) {
    return new SelectorQuery(
        "SELECT m_product_id AS id, name, value || ' - ' || name AS label",
        fromWhere, "ORDER BY value, name", true);
  }

  private SelectorQuery buildWarehouseQuery(SelectorRequest req) {
    // ETP-5573: a warehouse is scoped by its OWN organization (m_warehouse.ad_org_id), the same
    // way every other Etendo GO warehouse selector (sales order, goods receipt, ...) and
    // WarehouseLookupHelper do. It used to also require an ad_org_warehouse assignment row, but
    // Etendo GO never creates one when a warehouse is added, so every warehouse created from the
    // Warehouse window was silently missing from the Stock Report scope selector. For
    // selectedOrgId the root organization ('0') is accepted too, because onboarding warehouses
    // live there; roleOrgIds is the role's readable organizations, applied as-is.
    StringBuilder fromWhere = new StringBuilder(
        "FROM m_warehouse WHERE " + activePredicate(req) + ACTIVE_CLIENT_NAME_SEARCH);
    if (req.selectedOrgId != null) {
      fromWhere.append(" AND m_warehouse.ad_org_id IN (:selectedOrgId, '0')");
    }
    if (!req.roleOrgIds.isEmpty()) {
      fromWhere.append(" AND m_warehouse.ad_org_id IN (:roleOrgIds)");
    }
    appendIdsFilter(fromWhere, "m_warehouse_id", req);
    return new SelectorQuery(
        "SELECT m_warehouse_id AS id, name, name AS label",
        fromWhere, ORDER_BY_NAME, true);
  }

  private SelectorQuery buildProductCategoryQuery(SelectorRequest req) {
    // ETP-4967: excludes categories flagged EM_Etgo_IsSystemCategory='Y' (e.g. "Discounts",
    // which exists solely to hold the internal global-discount product ETGO_DTO) from the
    // report scope's category filter/grouping. COALESCE covers rows from before the column
    // existed, same as InventoryStockReportHandler's own exclusion.
    StringBuilder fromWhere = new StringBuilder("FROM m_product_category WHERE " + activePredicate(req)
        + ACTIVE_CLIENT_NAME_SEARCH
        + " AND COALESCE(em_etgo_issystemcategory, 'N') <> 'Y'");
    appendIdsFilter(fromWhere, "m_product_category_id", req);
    return new SelectorQuery(
        "SELECT m_product_category_id AS id, name, name AS label",
        fromWhere, ORDER_BY_NAME, true);
  }

  private SelectorQuery buildProjectQuery() {
    return new SelectorQuery(
        "SELECT c_project_id AS id, name, name AS label",
        new StringBuilder("FROM c_project WHERE isactive='Y'"
            + ACTIVE_CLIENT_NAME_SEARCH),
        ORDER_BY_NAME, true);
  }

  private SelectorQuery buildCostcenterQuery() {
    return new SelectorQuery(
        "SELECT c_costcenter_id AS id, name, name AS label",
        new StringBuilder("FROM c_costcenter WHERE isactive='Y'"
            + ACTIVE_CLIENT_NAME_SEARCH),
        ORDER_BY_NAME, true);
  }

  private SelectorQuery buildOrgQuery() {
    return new SelectorQuery(
        "SELECT ad_org_id AS id, name, name AS label",
        new StringBuilder("FROM ad_org WHERE isactive='Y' AND ad_org_id != '0'"
            + ACTIVE_CLIENT_NAME_SEARCH
            + " AND ad_org_id IN (:roleOrgIds)"),
        ORDER_BY_NAME, true);
  }

  private SelectorQuery buildAccountQuery(SelectorRequest req) {
    StringBuilder fromWhere = new StringBuilder(
        "FROM c_elementvalue ev WHERE ev.isactive='Y' AND ev.issummary='N'"
        + " AND ev.ad_client_id = :clientId"
        + " AND (ev.value ILIKE :search OR ev.name ILIKE :search)");
    if (req.selectedAcctSchemaId != null) {
      fromWhere.append(" AND ev.c_element_id IN"
          + " (SELECT c_element_id FROM c_acctschema_element"
          + " WHERE c_acctschema_id = :selectedAcctSchemaId AND c_element_id IS NOT NULL)");
    }
    return new SelectorQuery(
        "SELECT ev.value AS id, ev.value || ' - ' || ev.name AS name,"
        + " ev.value || ' - ' || ev.name AS label",
        fromWhere, "ORDER BY ev.value", true);
  }

  private SelectorQuery buildAcctschemaQuery() {
    return new SelectorQuery(
        "SELECT c_acctschema_id AS id, name, name AS label",
        new StringBuilder("FROM c_acctschema WHERE isactive='Y'"
            + ACTIVE_CLIENT_NAME_SEARCH),
        ORDER_BY_NAME, true);
  }

  /**
   * The fiscal years of the client. Each row also carries the year's first and last day
   * ({@code startDate} / {@code endDate}, {@code yyyy-MM-dd}, from its periods) so the report
   * view can preload a July-to-June year as 01/07 → today (ETP-6080).
   *
   * <p>With {@code selectedOrgId}, only the years of the calendar that org actually uses:
   * its own, or the one it inherits from its calendar owner ({@code ad_org_getcalendarowner}).
   * An org with no calendar owner (not ready) gets no years.</p>
   */
  private SelectorQuery buildYearQuery(SelectorRequest req) {
    StringBuilder fromWhere = new StringBuilder(
        "FROM c_year y JOIN c_calendar c ON c.c_calendar_id = y.c_calendar_id"
        + " WHERE y.isactive='Y' AND y.ad_client_id = :clientId"
        + " AND (y.year || ' (' || c.name || ')') ILIKE :search");
    if (req.selectedOrgId != null) {
      fromWhere.append(" AND c.c_calendar_id = (SELECT o.c_calendar_id FROM ad_org o"
          + " WHERE o.ad_org_id = ad_org_getcalendarowner(:selectedOrgId))");
    }
    return new SelectorQuery(
        "SELECT y.c_year_id AS id,"
        + " y.year || ' (' || c.name || ')' AS name,"
        + " y.year || ' (' || c.name || ')' AS label,"
        + " (SELECT to_char(MIN(p.startdate), 'YYYY-MM-DD') FROM c_period p"
        + " WHERE p.c_year_id = y.c_year_id) AS startdate,"
        + " (SELECT to_char(MAX(p.enddate), 'YYYY-MM-DD') FROM c_period p"
        + " WHERE p.c_year_id = y.c_year_id) AS enddate",
        fromWhere, "ORDER BY y.year DESC", true, new String[]{ "startDate", "endDate" });
  }

  /**
   * The currencies a report can be filtered by, scoped and ordered for the tenant.
   *
   * <p><b>Scope (ETP-5420).</b> {@code c_currency} is a global table holding the full ISO catalog
   * (~160 rows), so it must be scoped to the currencies the tenant actually uses: the client's base
   * currency, the selected organization's own currency and its accounting-schema currency, and
   * anything with an active {@code C_Conversion_Rate} row for this client (either direction). Same
   * rule as report-api.js's dev-plugin selector and /sales-order's CurrencyRatePicker.
   * {@code :clientId} and {@code :selectedOrgId} both live in {@code fromWhere}, so
   * {@code executeSelector} binds them on the count query as well as on the data query.</p>
   *
   * <p><b>Order (ETP-5483).</b> The default/first-choice currency must follow the ACTIVE
   * ORGANIZATION's own accounting-schema currency, not just the client's base currency — a
   * multi-org tenant can have an org whose general ledger is booked in a different currency than
   * {@code AD_Client.C_Currency_ID}. Same precedence as
   * {@code TaxReportHandler#resolveOrgAcctSchemaCurrency} /
   * {@code AgingReportHandler#resolveAcctSchemaForOrg} (ETP-4918), expressed in SQL instead of
   * Java since this is a plain selector query: {@code ad_org.c_acctschema_id} (the org's own
   * general-ledger FK) first, falling back to the first active {@code ad_org_acctschema} link.
   * Then the org's own currency, then the client's, then the rest by ISO code.</p>
   *
   * <p>{@code :selectedOrgId} and {@code :clientId} are never concatenated: they are bound as
   * real parameters by {@code executeSelector}'s per-query placeholder check. Without a selected
   * organization neither the scope nor the order references {@code :selectedOrgId}.</p>
   */
  private SelectorQuery buildCurrencyQuery(SelectorRequest req) {
    String clientCurrency = "(SELECT c_currency_id FROM ad_client WHERE ad_client_id = :clientId)";
    StringBuilder fromWhere = new StringBuilder("FROM c_currency WHERE isactive='Y'"
        + " AND (iso_code ILIKE :search OR description ILIKE :search)"
        + " AND (c_currency_id = " + clientCurrency);
    String orgFirst = "";
    if (req.selectedOrgId != null) {
      String orgCurrency =
          "(SELECT c_currency_id FROM ad_org WHERE ad_org_id = :selectedOrgId)";
      String orgAcctSchemaCurrency = "COALESCE("
          + "(SELECT acs.c_currency_id FROM ad_org o"
          + " JOIN c_acctschema acs ON acs.c_acctschema_id = o.c_acctschema_id"
          + " WHERE o.ad_org_id = :selectedOrgId),"
          + "(SELECT acs2.c_currency_id FROM ad_org_acctschema oas"
          + " JOIN c_acctschema acs2 ON acs2.c_acctschema_id = oas.c_acctschema_id"
          // Ordered so an org linked to several schemas always yields the same currency
          // (same pick as TaxReportHandler / AgingReportHandler: lowest schema id).
          + " WHERE oas.ad_org_id = :selectedOrgId AND oas.isactive = 'Y'"
          + " AND acs2.isactive = 'Y' ORDER BY acs2.c_acctschema_id LIMIT 1))";
      fromWhere.append(" OR c_currency_id = ").append(orgCurrency)
          .append(" OR c_currency_id = ").append(orgAcctSchemaCurrency);
      orgFirst = "WHEN c_currency_id = " + orgAcctSchemaCurrency + " THEN 0 "
          + "WHEN c_currency_id = " + orgCurrency + " THEN 1 ";
    }
    fromWhere.append(" OR EXISTS (SELECT 1 FROM c_conversion_rate cr"
        + " WHERE cr.isactive = 'Y' AND cr.ad_client_id IN (:clientId, '0')"
        + " AND (cr.c_currency_id = c_currency.c_currency_id"
        + " OR cr.c_currency_id_to = c_currency.c_currency_id)))");
    return new SelectorQuery(
        "SELECT c_currency_id AS id, iso_code AS name,"
        + " iso_code || ' - ' || description AS label",
        fromWhere,
        "ORDER BY (CASE " + orgFirst
        + "WHEN c_currency_id = " + clientCurrency + " THEN 2 ELSE 3 END), iso_code",
        true);
  }

  /** ETP-6618: the dynamic Tax Report's "+ Impuesto" filter (see {@link #CLIENT_OR_SYSTEM_NAME_SEARCH}). */
  private SelectorQuery buildTaxQuery(SelectorRequest req) {
    StringBuilder fromWhere = new StringBuilder("FROM c_tax WHERE " + activePredicate(req)
        + " AND" + CLIENT_OR_SYSTEM_NAME_SEARCH);
    // The view restores its selection from a link through `ids`.
    appendIdsFilter(fromWhere, "c_tax_id", req);
    return new SelectorQuery("SELECT c_tax_id AS id, name, name AS label", fromWhere,
        ORDER_BY_NAME, true);
  }

  /** ETP-6618: the dynamic Tax Report's "+ Categoría de Impuesto" filter, same scoping as {@code tax}. */
  private SelectorQuery buildTaxCategoryQuery(SelectorRequest req) {
    StringBuilder fromWhere = new StringBuilder("FROM c_taxcategory WHERE " + activePredicate(req)
        + " AND" + CLIENT_OR_SYSTEM_NAME_SEARCH);
    appendIdsFilter(fromWhere, "c_taxcategory_id", req);
    return new SelectorQuery("SELECT c_taxcategory_id AS id, name, name AS label", fromWhere,
        ORDER_BY_NAME, true);
  }

  // ---------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------

  private void bindSearchParameter(NativeQuery countQuery, NativeQuery dataQuery, String q) {
    String searchValue = "%" + q + "%";
    countQuery.setParameter(PARAM_SEARCH, searchValue);
    dataQuery.setParameter(PARAM_SEARCH, searchValue);
  }

  private void bindClientParameter(NativeQuery countQuery, NativeQuery dataQuery,
      String fromWhereStr, boolean bindClient, String clientId) {
    if (!bindClient) {
      return;
    }
    if (fromWhereStr.contains(sqlParameter(PARAM_CLIENT_ID))) {
      countQuery.setParameter(PARAM_CLIENT_ID, clientId);
    }
    dataQuery.setParameter(PARAM_CLIENT_ID, clientId);
  }

  /**
   * Binds an optional named parameter on whichever of {@code countQuery}/{@code dataQuery}
   * actually references it in its own SQL text.
   *
   * <p>Most optional parameters (selectedOrgId for product/warehouse/year, selectedAcctSchemaId
   * for account) live in the shared {@code fromWhere} fragment, so both queries reference them
   * identically. {@code buildCurrencyQuery}'s org-currency-first ordering (ETP-5483) is the one
   * exception: {@code :selectedOrgId} appears only in the {@code ORDER BY}, which
   * {@code countSql} never includes. Checking {@code countSql} and {@code dataSql}
   * independently — instead of a single shared {@code fromWhereStr} check — binds it on
   * {@code dataQuery} without ever attempting to bind it on {@code countQuery}, where Hibernate
   * would reject it as an unknown parameter.
   */
  private void bindOptionalParameter(NativeQuery countQuery, NativeQuery dataQuery,
      String countSql, String dataSql, String parameterName, String parameterValue) {
    if (parameterValue == null) {
      return;
    }
    String placeholder = sqlParameter(parameterName);
    if (countSql.contains(placeholder)) {
      countQuery.setParameter(parameterName, parameterValue);
    }
    if (dataSql.contains(placeholder)) {
      dataQuery.setParameter(parameterName, parameterValue);
    }
  }

  /** List-valued counterpart of {@link #bindOptionalParameter}; same per-query independence. */
  private void bindOptionalListParameter(NativeQuery countQuery, NativeQuery dataQuery,
      String countSql, String dataSql, String parameterName, List<String> parameterValues) {
    if (parameterValues.isEmpty()) {
      return;
    }
    String placeholder = sqlParameter(parameterName);
    if (countSql.contains(placeholder)) {
      countQuery.setParameterList(parameterName, parameterValues);
    }
    if (dataSql.contains(placeholder)) {
      dataQuery.setParameterList(parameterName, parameterValues);
    }
  }

  private JSONArray toJsonItems(List<Object[]> rows, String[] extraKeys) throws JSONException {
    JSONArray items = new JSONArray();
    for (Object[] row : rows) {
      JSONObject item = new JSONObject();
      item.put("id", toText(row[0]));
      item.put("name", toText(row[1]));
      item.put("label", toText(row[2]));
      for (int i = 0; i < extraKeys.length; i++) {
        item.put(extraKeys[i], toText(row[3 + i]));
      }
      items.put(item);
    }
    return items;
  }

  private String toText(Object value) {
    return value != null ? value.toString() : "";
  }

  private String sqlParameter(String parameterName) {
    return ":" + parameterName;
  }

  /**
   * Returns the ID only if it is a valid Etendo hex/UUID string, null otherwise.
   */
  private String safeId(String id) {
    if (id == null) return null;
    String trimmed = id.trim();
    return (trimmed.matches("[0-9A-Fa-f\\-]+") && trimmed.length() <= 36) ? trimmed : null;
  }

  private void sendError(HttpServletResponse response, int status, String message)
      throws IOException {
    try {
      JSONObject body = new JSONObject();
      body.put("error", message);
      response.setStatus(status);
      response.setContentType(ContentType.APPLICATION_JSON.getMimeType());
      response.setCharacterEncoding(StandardCharsets.UTF_8.name());
      response.getWriter().write(body.toString());
    } catch (JSONException ex) {
      log.error("Failed to write error response", ex);
    }
  }
}
