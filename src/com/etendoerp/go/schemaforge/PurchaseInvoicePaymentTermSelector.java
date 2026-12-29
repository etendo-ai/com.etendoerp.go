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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.client.kernel.RequestContext;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.model.financialmgmt.payment.PaymentTerm;

/**
 * The SELECTOR of the purchase invoice header's {@code paymentTerms} when the caller asks for terms
 * without installments ({@code excludeInstallments=Y}, ETP-6360).
 *
 * <p>The invoice inbox confirms a single due date, so it cannot represent a term that spreads the
 * payment over several schedule entries. The purchase invoice window itself still offers them, so
 * the restriction is opt-in by request parameter and lives here, in the purchase invoice header's
 * own customization, not in the generic selector. Without the parameter (and for a value lookup by
 * {@code id}) the request falls through to the generic selector, which stays the one that defines
 * the list.</p>
 *
 * <p>Active terms of the client the role can read, from the organization of the document (the
 * {@code organization} parameter when the role can read it, else the session's) and its ancestors,
 * without any installment line; {@code q} matches the name, case-insensitive. Answers in the shape
 * of the generic selector.</p>
 */
final class PurchaseInvoicePaymentTermSelector {

  static final String PARAM_EXCLUDE_INSTALLMENTS = "excludeInstallments";
  private static final String FIELD_PAYMENT_TERMS = "paymentTerms";
  private static final String COLUMN_PAYMENT_TERM = "C_PaymentTerm_ID";
  private static final String PARAM_SEARCH = "q";
  private static final String PARAM_LIMIT = "limit";
  private static final String PARAM_OFFSET = "offset";
  private static final String PARAM_ID = "id";
  private static final String[] ORGANIZATION_PARAMS = { "organization", "AD_Org_ID" };
  private static final int DEFAULT_LIMIT = 20;
  private static final int MAX_LIMIT = 1000;
  private static final String SYSTEM_ORG = "0";

  private PurchaseInvoicePaymentTermSelector() {
  }

  /**
   * Serves the selector, or answers {@code null} when the request is not this selector (another
   * field, no {@code excludeInstallments=Y}, or a lookup of one value by {@code id}).
   *
   * @param context the request context
   * @return the selector response, or {@code null}
   */
  static NeoResponse handleIfPaymentTermSelector(NeoContext context) {
    if (context == null || context.getEndpointType() != NeoEndpointType.SELECTOR
        || !isPaymentTermField(context.getFieldName())
        || !"Y".equalsIgnoreCase(param(context, PARAM_EXCLUDE_INSTALLMENTS))
        || param(context, PARAM_ID) != null) {
      return null;
    }
    try {
      int limit = intParam(context, PARAM_LIMIT, DEFAULT_LIMIT, 1, MAX_LIMIT);
      int offset = intParam(context, PARAM_OFFSET, 0, 0, Integer.MAX_VALUE);
      return NeoResponse.ok(page(context, limit, offset));
    } catch (JSONException e) {
      return NeoResponse.error(500, "Error querying the payment terms");
    }
  }

  private static boolean isPaymentTermField(String fieldName) {
    return FIELD_PAYMENT_TERMS.equals(fieldName) || COLUMN_PAYMENT_TERM.equalsIgnoreCase(fieldName);
  }

  private static JSONObject page(NeoContext context, int limit, int offset) throws JSONException {
    Map<String, Object> params = new java.util.HashMap<>();
    StringBuilder where = new StringBuilder("as pt where pt.active = true")
        .append(" and not exists (select 1 from FinancialMgmtPaymentTermLine l")
        .append(" where l.paymentTerms.id = pt.id)");
    List<String> orgs = organizations(context);
    if (!orgs.isEmpty()) {
      where.append(" and pt.organization.id in (:orgs)");
      params.put("orgs", orgs);
    }
    String search = param(context, PARAM_SEARCH);
    if (search != null) {
      where.append(" and lower(pt.name) like :search");
      params.put("search", "%" + search.toLowerCase(Locale.ROOT) + "%");
    }
    where.append(" order by pt.name, pt.id");
    OBQuery<PaymentTerm> query = OBDal.getInstance().createQuery(PaymentTerm.class,
        where.toString());
    query.setNamedParameters(params);
    int total = query.count();
    query.setFirstResult(offset);
    query.setMaxResult(limit);
    JSONArray items = new JSONArray();
    for (PaymentTerm term : query.list()) {
      String label = term.getIdentifier();
      items.put(new JSONObject().put("id", term.getId()).put("label", label).put("name", label));
    }
    return new JSONObject().put("items", items).put("columns", new JSONArray())
        .put("totalCount", total).put("hasMore", (long) offset + limit < total);
  }

  /** The organization of the document and its ancestors, plus {@code *}; empty when unknown. */
  private static List<String> organizations(NeoContext context) {
    OBContext obCtx = OBContext.getOBContext();
    String requested = null;
    for (String name : ORGANIZATION_PARAMS) {
      requested = requested != null ? requested : param(context, name);
    }
    String org = CurrencyOptionsHandler.readableOrganization(requested, obCtx);
    if (org == null) {
      return List.of();
    }
    List<String> orgs = new ArrayList<>(obCtx.getOrganizationStructureProvider()
        .getParentList(org, true));
    if (!orgs.contains(SYSTEM_ORG)) {
      orgs.add(SYSTEM_ORG);
    }
    return orgs;
  }

  /** A parameter of the context (MCP) or, failing that, of the current HTTP request (REST). */
  private static String param(NeoContext context, String name) {
    Map<String, String> query = context.getQueryParams();
    String value = query != null ? StringUtils.trimToNull(query.get(name)) : null;
    if (value != null) {
      return value;
    }
    HttpServletRequest request = RequestContext.get() != null ? RequestContext.get().getRequest()
        : null;
    return request != null ? StringUtils.trimToNull(request.getParameter(name)) : null;
  }

  private static int intParam(NeoContext context, String name, int fallback, int min, int max) {
    String raw = param(context, name);
    if (raw == null) {
      return fallback;
    }
    try {
      return Math.max(min, Math.min(max, Integer.parseInt(raw)));
    } catch (NumberFormatException e) {
      return fallback;
    }
  }
}
