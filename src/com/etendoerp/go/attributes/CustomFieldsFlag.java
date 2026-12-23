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

package com.etendoerp.go.attributes;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.openbravo.client.kernel.RequestContext;
import org.openbravo.dal.core.OBContext;

import com.etendoerp.go.common.GoAccountResolver;
import com.etendoerp.go.featureflags.FeatureFlagContext;
import com.etendoerp.go.featureflags.GoFeatureFlags;
import com.etendoerp.go.oauth2.PublicApiKeyAttribution;
import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoErrorResponses;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.usageevents.PublicApiCaller;

/**
 * ETP-6587 — the one gate of the {@value GoFeatureFlags#FLAG_CUSTOM_FIELDS} flag (custom fields,
 * etendo-ai/etendo-ai#12). Retiring the flag is a grep for this class. It is the <b>only</b> reader
 * of the flag: never evaluate the key anywhere else.
 *
 * <p><b>Evaluate at request entry.</b> {@link #isEnabled()} resolves the account from the
 * {@code OBContext} user, which exists only while the request runs as the account owner. Nothing is
 * cached: every call asks {@link GoFeatureFlags}, which owns any caching of the evaluation.
 *
 * <p><b>Per person in the app and MCP, per tenant on the public API</b> (ETP-6831). A public API
 * request is evaluated for the tenant owner's account, never for the key's user, so every key of a
 * tenant gets the same {@code custom_fields} contract; see {@link #isEnabled()}.
 *
 * <p><b>Off is the default.</b> {@link GoFeatureFlags#isEnabled} answers {@code false} for an
 * unconfigured flag, an unreachable control plane and any evaluation error; no method throws.
 *
 * <p><b>What it gates</b> (off: {@link #featureDisabled()}, 403 {@code feature_disabled}):
 * <ul>
 *   <li>every request on the {@code attribute-definition} spec — its customizations
 *       ({@code AttributeDefinitionReadHandler}, {@code AttributeValueHandler},
 *       {@code AttributeEnumOptionHandler}) call {@link #refusalIfDisabled()} first in
 *       {@code handle}, so every surface on every channel is covered;</li>
 *   <li>any NEO CRUD request of any spec that carries an attribute list parameter
 *       ({@link #LIST_PARAMETERS}): the one shared toggle point, {@link #refusalForListParameters},
 *       is called by {@code NeoServletSupport.handleWithDefaultStep}. The parameters are refused,
 *       never silently ignored; a request without them is untouched and does not evaluate the
 *       flag;</li>
 *   <li>{@code capabilities.customFields} of {@code SFWindowAccessMap}, through
 *       {@link #isEnabledFor(String)}.</li>
 * </ul>
 *
 * <p><b>Not every refusal is the 403.</b> {@code NeoWritePreflight} runs before the customizations,
 * so with the flag off a REST {@code POST}/{@code PUT} on the spec that carries a reference
 * ({@code spec}/{@code table} of a definition, {@code attributeDefinition} of a value or an option)
 * is refused first with 422 {@code REFERENCE_NOT_ALLOWED}: the selector it is verified against is
 * itself behind this gate and answers no rows. A missing row gives the preflight's 404 and an
 * unknown reference its 400. Nothing is persisted on any path; only the status differs. Clients
 * decide availability from {@code capabilities.customFields}, never from a write's status.
 *
 * <p>The flag gates behaviour, not schema: the {@code ETGO_ATTR_*} tables, the spec and its AD rows
 * ship unconditionally.
 */
public final class CustomFieldsFlag {

  /** The {@code error.code} of the refusal a gated request answers while the flag is off. */
  public static final String CODE_FEATURE_DISABLED = "feature_disabled";

  /** The message key of that refusal ({@code neo_hints_*.properties}). */
  public static final String MSG_DISABLED = "ETGO_CustomFieldsDisabled";

  /** An HQL predicate no row satisfies, ANDed into the spec's reads while the flag is off. */
  static final String NO_ROWS_PREDICATE = "1 = 0";

  /**
   * The list query parameters that drive the custom fields list behaviour: the grid payload
   * ({@link AttributeGridPayload#REQUEST_PARAMETER}) and the filter/sort parameters parsed by
   * {@link AttributeListRequest}. Presence alone is enough to be gated, whatever the value.
   */
  static final Set<String> LIST_PARAMETERS = Set.of(AttributeGridPayload.REQUEST_PARAMETER,
      AttributeListRequest.FILTERS, AttributeListRequest.FILTER_DEF, AttributeListRequest.FILTER_MIN,
      AttributeListRequest.FILTER_MAX, AttributeListRequest.FILTER_PREFIX,
      AttributeListRequest.FILTER_EQ, AttributeListRequest.SORT_DEF, AttributeListRequest.SORT_DIR);

  private CustomFieldsFlag() {
  }

  /**
   * The refusal every gated request answers while the flag is off: {@code 403} with
   * {@code error.code = feature_disabled} and {@code messageKeys = [ETGO_CustomFieldsDisabled]}, the
   * same envelope as the other backend flags' refusals.
   *
   * @return the 403 response
   */
  public static NeoResponse featureDisabled() {
    return NeoErrorResponses.toResponse(403, CODE_FEATURE_DISABLED,
        NeoMessageText.text(MSG_DISABLED), List.of(MSG_DISABLED));
  }

  /**
   * The spec-level toggle point of the {@code attribute-definition} customizations.
   *
   * @return {@link #featureDisabled()} when the flag is off for the request account, otherwise
   *     {@code null} (the request proceeds)
   */
  public static NeoResponse refusalIfDisabled() {
    return isEnabled() ? null : featureDisabled();
  }

  /**
   * The read predicate of the {@code attribute-definition} customizations while the flag is off.
   *
   * <p>A {@code ?_distinct=<field>} value fetch never runs the pre-hooks ({@code NeoCrudHandler}
   * serves it before dispatching), so {@link #refusalIfDisabled()} does not reach it; it does apply
   * {@code NeoHandler#readPredicates}. Off, this predicate matches no row, so the distinct values of
   * the spec come back empty instead of leaking definition names. Every other read is already
   * refused by the pre-hook before the predicate is used.
   *
   * @return a single always-false HQL predicate when the flag is off, otherwise an empty list
   */
  public static List<String> readPredicatesIfDisabled() {
    return isEnabled() ? List.of() : List.of(NO_ROWS_PREDICATE);
  }

  /**
   * The shared toggle point for attribute list parameters on any spec. Evaluates the flag only
   * when the request carries one of {@link #LIST_PARAMETERS}.
   *
   * @param context the NEO request; {@code null} or a request without query parameters is untouched
   * <p>With the flag on, the parameters are accepted only on the header list of a window that
   * accepts custom fields ({@link CustomFieldTargets#refusalUnlessHeaderRequest}), never on a read by
   * id ({@link AttributeListRequest#refusalWithRecordId}: {@code ?id=} or the path id), and only when
   * they are consistent ({@link AttributeListRequest#refusal}): an orphan parameter is refused rather than ignored.
   * A {@code _distinct} value fetch (ETP-6832), a {@code _summary} fetch and the whole-set aggregates of a list
   * (ETP-6833) run this check from {@code CustomFieldsListContributor#listNarrowing} and then apply the filter.</p>
   *
   * @return {@link #featureDisabled()} when the request carries an attribute list parameter and the
   *     flag is off, the window refusal when the list is not an allowed window's header, otherwise
   *     {@code null}
   */
  public static NeoResponse refusalForListParameters(NeoContext context) {
    if (context == null || !carriesListParameter(context.getQueryParams())) {
      return null;
    }
    NeoResponse refusal = windowRefusal(context);
    if (refusal != null) {
      return refusal;
    }
    NeoResponse withRecordId = AttributeListRequest.refusalWithRecordId(context);
    return withRecordId != null ? withRecordId : AttributeListRequest.refusal(context.getQueryParams());
  }

  /**
   * The same toggle point for an attribute condition of the list's {@code criteria} (ETP-6828), run by the contributor
   * that is about to serve it: it depends on no detection of the condition in the request.
   *
   * @param context the NEO request
   * @return the refusal, or {@code null} when the request may use the condition; a read by id never may
   */
  static NeoResponse refusalForCriteriaCondition(NeoContext context) {
    NeoResponse refusal = windowRefusal(context);
    if (refusal != null) {
      return refusal;
    }
    return context.isReadById() ? AttributeListRequest.recordIdRefusal()
        : AttributeListRequest.refusal(context.getQueryParams());
  }

  /** The refusal of the flag being off, else of a request that is not an allowed window's header. */
  private static NeoResponse windowRefusal(NeoContext context) {
    NeoResponse disabled = refusalIfDisabled();
    return disabled != null ? disabled : CustomFieldTargets.refusalUnlessHeaderRequest(context);
  }

  /**
   * Whether the parameters name any attribute list parameter.
   *
   * @param params the request query parameters; may be {@code null}
   * @return {@code true} when at least one of {@link #LIST_PARAMETERS} is present, or the {@code criteria} holds an
   *     attribute condition (ETP-6828)
   */
  static boolean carriesListParameter(Map<String, String> params) {
    if (params == null || params.isEmpty()) {
      return false;
    }
    for (String key : LIST_PARAMETERS) {
      if (params.containsKey(key)) {
        return true;
      }
    }
    return AttributeListRequest.carriesCriteriaFilter(params);
  }

  /**
   * Whether custom fields are enabled for the current request. Call it at request entry only.
   *
   * <ul>
   *   <li><b>App and MCP</b> (per person): targeted on the {@code ETGO_ACCOUNT} email of the
   *       request user ({@link GoAccountResolver#currentAccountEmail()}) plus the tenant of the
   *       current {@link OBContext}.</li>
   *   <li><b>Public API</b> (per tenant, ETP-6831): when the request carries a
   *       {@link PublicApiCaller} ({@link PublicApiKeyAttribution}), targeted on the email of the
   *       key's tenant <b>owner</b> ({@link GoAccountResolver#tenantOwnerAccountEmail(String)})
   *       plus that tenant, never on the key's own user. Every key of a tenant therefore sees the
   *       same contract whoever its user is. A tenant whose owner does not resolve evaluates with
   *       no account, so the flag reads off; it never falls back to the key's user.</li>
   * </ul>
   *
   * @return {@code true} only when the flag resolves to on; {@code false} otherwise
   */
  public static boolean isEnabled() {
    PublicApiCaller caller = currentPublicApiCaller();
    if (caller != null) {
      String tenant = StringUtils.defaultIfBlank(caller.clientId(), currentClientId());
      return isEnabled(GoAccountResolver.tenantOwnerAccountEmail(tenant), tenant);
    }
    return isEnabled(GoAccountResolver.currentAccountEmail(), currentClientId());
  }

  /**
   * The public API caller of the request being served, read from the request the kernel filter
   * binds to {@link RequestContext}. {@code null} outside a request (a background thread) or on any
   * request that is not a public API key's.
   */
  private static PublicApiCaller currentPublicApiCaller() {
    try {
      RequestContext requestContext = RequestContext.get();
      return requestContext == null ? null
          : PublicApiKeyAttribution.of(requestContext.getRequest());
    } catch (RuntimeException e) {
      return null; // targeting enrichment must never fail the request
    }
  }

  /**
   * Whether custom fields are enabled for an explicit account and tenant, for callers that do not
   * run as the account owner.
   *
   * @param accountEmail the account email captured at request entry; blank is omitted, so an email
   *     rule does not match and the default stays off
   * @param clientId the tenant, published as {@link FeatureFlagContext#ATTRIBUTE_CLIENT_ID};
   *     blank is omitted
   * @return {@code true} only when the flag resolves to on; {@code false} otherwise
   */
  public static boolean isEnabled(String accountEmail, String clientId) {
    return GoFeatureFlags.isEnabled(GoFeatureFlags.FLAG_CUSTOM_FIELDS,
        FeatureFlagContext.forAccount(accountEmail)
            .with(FeatureFlagContext.ATTRIBUTE_CLIENT_ID, clientId));
  }

  /**
   * Whether custom fields are enabled for an account the caller has already resolved, on the
   * current request's tenant. Used by {@code SFWindowAccessMap}, which resolves the account once for
   * every capability it publishes and republishes this answer as {@code capabilities.customFields},
   * so the browser never evaluates the flag itself.
   *
   * @param accountEmail the {@code ETGO_ACCOUNT} email the flag is targeted on; blank means no
   *     account, which no per-account rule matches
   * @return {@code true} only when the flag resolves to on; {@code false} otherwise
   */
  public static boolean isEnabledFor(String accountEmail) {
    return isEnabled(accountEmail, currentClientId());
  }

  /** The tenant of the current {@link OBContext}, or {@code null} when there is none. */
  private static String currentClientId() {
    try {
      OBContext obContext = OBContext.getOBContext();
      return obContext == null || obContext.getCurrentClient() == null
          ? null
          : obContext.getCurrentClient().getId();
    } catch (RuntimeException e) {
      return null; // targeting enrichment must never fail the request
    }
  }
}
