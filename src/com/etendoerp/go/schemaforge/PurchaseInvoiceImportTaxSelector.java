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

import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.servlet.http.HttpServletRequest;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.criterion.Restrictions;
import org.openbravo.client.kernel.RequestContext;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Column;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.ui.Tab;
import org.openbravo.model.financialmgmt.tax.TaxRate;

import com.etendoerp.go.schemaforge.data.SFEntity;

/**
 * ETP-6284 — the SELECTOR of {@code tax} on the purchase invoice's tax lines: the generic selector
 * of the column ({@code C_InvoiceTax.C_Tax_ID}, its validation rule and policies, the same context)
 * narrowed to the import taxes {@link PurchaseInvoiceTaxExtension#isImportTaxName} accepts — the
 * predicate {@link PurchaseInvoiceTaxExtension#offersReference} applies to a write.
 *
 * <p><b>Why.</b> The write refuses any tax that is not an import tax, and its refusal tells the
 * caller to pick a value {@code etendo_selectors} returns. While the selector answered the generic
 * list (every purchase tax, 550 on a Spanish tenant) an agent could pick "Adquisiciones IVA 21%",
 * be refused, and pick it again. Served here, REST {@code …/tax/selectors/tax}, MCP
 * {@code etendo_selectors}, the selector check of a write ({@code NeoCustomizedSelectorCheck}) and
 * the options a refusal carries all read one list.
 *
 * <p>The generic selector is read whole (pages of {@value #PAGE_SIZE}, at most {@value #MAX_PAGES}),
 * filtered, then paged here, so a page is never short and {@code totalCount} counts import taxes
 * only. The SPA's import-tax card does not use this selector (it filters the purchase-line tax
 * catalog with the same criterion, {@code selectImportTaxOptions}), so no screen changes.
 */
final class PurchaseInvoiceImportTaxSelector {

  static final int PAGE_SIZE = 1000;
  static final int MAX_PAGES = 20;
  static final int DEFAULT_LIMIT = 50;
  private static final int MAX_LIMIT = 1000;
  private static final String COLUMN_TAX = "C_Tax_ID";
  private static final String PARAM_SEARCH = "q";
  private static final String PARAM_LIMIT = "limit";
  private static final String PARAM_OFFSET = "offset";
  private static final String KEY_ITEMS = "items";
  private static final String KEY_HAS_MORE = "hasMore";
  private static final String KEY_TOTAL = "totalCount";

  private PurchaseInvoiceImportTaxSelector() {
  }

  /**
   * Serves the selector of the tax line's {@code tax}, or answers {@code null} when the request is
   * not that selector or the column cannot be resolved (the generic selector then answers).
   *
   * @param context the request context
   * @return the selector response, or {@code null}
   */
  static NeoResponse handleIfTaxSelector(NeoContext context) {
    if (context == null || context.getEndpointType() != NeoEndpointType.SELECTOR
        || !isTaxField(context.getFieldName())) {
      return null;
    }
    Column column = taxColumn(context.getAdTab());
    if (column == null) {
      return null;
    }
    Map<String, String> params = requestParams(context);
    String search = StringUtils.trimToNull(params.remove(PARAM_SEARCH));
    int limit = intParam(params.remove(PARAM_LIMIT), DEFAULT_LIMIT, 1, MAX_LIMIT);
    int offset = intParam(params.remove(PARAM_OFFSET), 0, 0, Integer.MAX_VALUE);
    try {
      return importTaxPage(context.getSfEntity(), column, search, params, limit, offset);
    } catch (JSONException e) {
      return NeoResponse.error(500, "Error querying the import taxes: " + e.getMessage());
    }
  }

  static boolean isTaxField(String fieldName) {
    return PurchaseInvoiceTaxExtension.FIELD_TAX.equals(fieldName)
        || COLUMN_TAX.equalsIgnoreCase(fieldName);
  }

  /**
   * Reads the generic selector to the end, keeps the import taxes and serves the requested page in
   * the generic selector's shape (its {@code columns} and any other key kept). A generic error is
   * answered as it came.
   */
  private static NeoResponse importTaxPage(SFEntity entity, Column column, String search,
      Map<String, String> contextParams, int limit, int offset) throws JSONException {
    List<JSONObject> imports = new ArrayList<>();
    JSONObject shape = null;
    for (int page = 0; page < MAX_PAGES; page++) {
      NeoResponse generic = NeoSelectorService.querySelectorByColumn(entity, column, COLUMN_TAX,
          search, PAGE_SIZE, page * PAGE_SIZE, contextParams);
      if (generic == null || generic.getHttpStatus() >= 400 || generic.getBody() == null) {
        return generic;
      }
      JSONObject body = generic.getBody();
      shape = shape == null ? body : shape;
      imports.addAll(importItems(body.optJSONArray(KEY_ITEMS)));
      if (!body.optBoolean(KEY_HAS_MORE, false)) {
        break;
      }
    }
    return NeoResponse.ok(page(shape, imports, limit, offset));
  }

  /** The items whose tax is an import tax, in the generic selector's order. */
  private static List<JSONObject> importItems(JSONArray items) {
    List<JSONObject> kept = new ArrayList<>();
    if (items == null || items.length() == 0) {
      return kept;
    }
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < items.length(); i++) {
      JSONObject item = items.optJSONObject(i);
      String id = item == null ? null : StringUtils.trimToNull(item.optString("id", null));
      if (id != null) {
        ids.add(id);
      }
    }
    Set<String> importIds = importTaxIds(ids);
    for (int i = 0; i < items.length(); i++) {
      JSONObject item = items.optJSONObject(i);
      if (item != null && importIds.contains(item.optString("id", null))) {
        kept.add(item);
      }
    }
    return kept;
  }

  /**
   * The ids among {@code ids} whose tax is an import tax ({@link
   * PurchaseInvoiceTaxExtension#isImportTaxName}, the predicate of the write check), read in one
   * query. Admin mode: the generic selector already decided what the caller may see.
   */
  private static Set<String> importTaxIds(List<String> ids) {
    Set<String> importIds = new HashSet<>();
    if (ids.isEmpty()) {
      return importIds;
    }
    OBContext.setAdminMode(true);
    try {
      OBCriteria<TaxRate> criteria = OBDal.getInstance().createCriteria(TaxRate.class);
      criteria.add(Restrictions.in(TaxRate.PROPERTY_ID, ids));
      criteria.setFilterOnActive(false);
      for (TaxRate tax : criteria.list()) {
        if (PurchaseInvoiceTaxExtension.isImportTaxName(tax.getName())) {
          importIds.add(tax.getId());
        }
      }
      return importIds;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private static JSONObject page(JSONObject shape, List<JSONObject> matching, int limit,
      int offset) throws JSONException {
    JSONArray items = new JSONArray();
    int end = (int) Math.min((long) offset + limit, matching.size());
    for (int i = Math.min(offset, matching.size()); i < end; i++) {
      items.put(matching.get(i));
    }
    JSONObject result = shape == null ? new JSONObject() : new JSONObject(shape.toString());
    if (!result.has("columns")) {
      result.put("columns", new JSONArray());
    }
    return result.put(KEY_ITEMS, items).put(KEY_TOTAL, matching.size())
        .put(KEY_HAS_MORE, end < matching.size());
  }

  /** The tax column of the tab's table, or {@code null} when it cannot be read. */
  private static Column taxColumn(Tab adTab) {
    Table table = adTab == null ? null : adTab.getTable();
    if (table == null) {
      return null;
    }
    OBContext.setAdminMode(true);
    try {
      for (Column column : table.getADColumnList()) {
        if (COLUMN_TAX.equalsIgnoreCase(column.getDBColumnName())) {
          return column;
        }
      }
      return null;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * The request's parameters: those of the current HTTP request (REST {@code ?q=&limit=} and the
   * record context), overlaid with the context's own (MCP {@code etendo_selectors} and the write
   * check put theirs there, {@code q} included).
   */
  private static Map<String, String> requestParams(NeoContext context) {
    Map<String, String> params = new HashMap<>();
    HttpServletRequest request = RequestContext.get() != null ? RequestContext.get().getRequest()
        : null;
    if (request != null) {
      Enumeration<String> names = request.getParameterNames();
      while (names != null && names.hasMoreElements()) {
        String name = names.nextElement();
        params.put(name, request.getParameter(name));
      }
    }
    if (context.getQueryParams() != null) {
      params.putAll(context.getQueryParams());
    }
    return params;
  }

  private static int intParam(String raw, int fallback, int min, int max) {
    if (StringUtils.isBlank(raw)) {
      return fallback;
    }
    try {
      return Math.max(min, Math.min(max, Integer.parseInt(raw.trim())));
    } catch (NumberFormatException e) {
      return fallback;
    }
  }
}
