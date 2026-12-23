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
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.servlet.http.HttpServletResponse;

import org.apache.commons.lang3.StringUtils;
import org.openbravo.service.json.DefaultJsonDataService;
import org.openbravo.service.json.JsonConstants;

/**
 * Resolves the {@link NeoHandler#readPredicates} an entity's customization declares, as one HQL
 * expression ready to be ANDed into a list read (ETP-5009).
 *
 * <p>The single place every generic list read asks for them — the REST list {@code GET}, the REST
 * {@code ?_distinct=} value fetch and MCP {@code etendo_list} — so the three cannot disagree about
 * which rows exist. Resolution goes through {@link NeoExtensionDispatcher#resolveOnly}, i.e. the
 * same order every other surface uses: the {@link NeoExtension} annotation first, the entity's
 * {@code Java_Qualifier} second, with the resolver the channel's callers already use.</p>
 *
 * <p>Nothing here names an entity: what to restrict is entirely the customization's decision.
 * Nothing is swallowed either: a customization that throws propagates to the caller's own error
 * handling, so a read never silently returns the rows a predicate was meant to exclude.</p>
 *
 * <p>The same lookup also serves {@link NeoHandler#filterAliases} (ETP-5705) through
 * {@link #resolveFilterAliases}, so a list read finds its predicates and its aliases on the same
 * customization.</p>
 */
public final class NeoReadPredicates {

  private static final String HQL_AND = " and ";

  private NeoReadPredicates() {
  }

  /**
   * The combined read predicate the entity's customization declares for this read.
   *
   * @param context the read context; its spec, entity and {@code SFEntity} qualifier select the
   *                customization. May be {@code null}, which declares nothing
   * @param channel the caller family, which selects the qualifier resolver
   * @return the declared predicates, each parenthesised and joined with {@code and}, or
   *         {@code null} when the entity has no customization or it declares none
   */
  public static String resolve(NeoContext context, NeoExtensionChannel channel) {
    NeoHandler customization = customization(context, channel);
    if (customization == null) {
      return null;
    }
    return join(customization.readPredicates(context));
  }

  /**
   * The {@link NeoHandler#filterAliases} the entity's customization declares for this read
   * (ETP-5705), resolved through the same customization lookup as {@link #resolve}.
   *
   * @param context the read context; may be {@code null}, which declares nothing
   * @param channel the caller family, which selects the qualifier resolver
   * @return the declared aliases, never {@code null}; empty when the entity has no customization
   *         or it declares none
   */
  public static Map<String, String> resolveFilterAliases(NeoContext context,
      NeoExtensionChannel channel) {
    NeoHandler customization = customization(context, channel);
    if (customization == null) {
      return Collections.emptyMap();
    }
    Map<String, String> aliases = customization.filterAliases(context);
    return aliases == null ? Collections.emptyMap() : aliases;
  }

  /** The entity's READ customization for this context, or {@code null} when it has none. */
  private static NeoHandler customization(NeoContext context, NeoExtensionChannel channel) {
    if (context == null) {
      return null;
    }
    return NeoExtensionDispatcher.resolveOnly(NeoExtensionRequest.builder()
        .qualifier(context.getSfEntity() != null ? context.getSfEntity().getJavaQualifier() : null)
        .specName(context.getSpecName())
        .entityName(context.getEntityName())
        .surface(NeoExtensionSurface.READ)
        .channel(channel)
        .context(context)
        .build());
  }

  /**
   * The page an entity customization took over for a REST list {@code GET} ({@link NeoHandler#listPage}).
   *
   * @param context the REST list read context
   * @return the page, or {@code null} when there is no customization or it declines
   */
  static NeoListPage resolveListPage(NeoContext context) {
    if (context == null || context.getRecordId() != null) {
      return null;
    }
    NeoHandler customization = customization(context, NeoExtensionChannel.REST_SINGLE);
    NeoListPage customized = customization == null ? null : customization.listPage(context);
    return customized != null ? customized : NeoListContributors.listPage(context,
        resolve(context, NeoExtensionChannel.REST_SINGLE));
  }

  /**
   * The body of a REST {@code GET}: core's fetch, the page a list customization took over
   * ({@link #resolveListPage}), or, for a {@code _summary} fetch a list contributor narrows (a custom-field filter,
   * ETP-6833), the summary over the narrowed set ({@link NeoListAggregateQuery#summaryResponse}). Core's summary
   * cannot see a contributor's parameters, and the contributor's page does not apply to an aggregate.
   *
   * @param context     the REST read context
   * @param jsonService core's data service
   * @param params      the DAL params of the read
   * @return core's response JSON, as a string
   * @throws NeoRefusalException when the list page refuses its parameters: the keyed, translated refusal it threw
   *     (ETP-6591), or a plain 400 with the message of an {@link IllegalArgumentException}
   * @throws Exception when core's fetch fails
   */
  static String fetchRead(NeoContext context, DefaultJsonDataService jsonService, Map<String, String> params)
      throws Exception {
    String summary = narrowedSummary(context, params);
    if (summary != null) {
      return summary;
    }
    NeoListPage customPage;
    try {
      customPage = resolveListPage(context);
    } catch (IllegalArgumentException e) {
      // a plain IAE has no catalog key: getMessageKey() is null here
      throw new NeoRefusalException(NeoResponse.error(HttpServletResponse.SC_BAD_REQUEST, e.getMessage()), null);
    }
    boolean contributed = NeoContributedCriteria.of(context) != null;
    if (customPage == null) {
      if (contributed) {
        // Core cannot resolve a contributed condition (ETP-6828): refused, never answered with a wrong list.
        throw NeoQueryParamGuard.refusalException(NeoQueryParamGuard.CRITERIA);
      }
      return jsonService.fetch(params);
    }
    Map<String, String> rowParams = params;
    if (contributed) {
      // The page's ids already meet the criteria, whose markers would match no row here.
      rowParams = new HashMap<>(params);
      rowParams.remove(NeoQueryParamGuard.CRITERIA);
    }
    return NeoCustomListPage.fetch(jsonService, rowParams, customPage);
  }

  /**
   * The {@code _summary} body over the set the list contributors narrow, or {@code null} when the read is not a
   * summary or no contributor narrows it (core answers it then, unchanged).
   *
   * @throws NeoRefusalException when a contributor refuses a parameter it owns
   */
  private static String narrowedSummary(NeoContext context, Map<String, String> params) throws Exception {
    if (context == null || StringUtils.isBlank(params.get(JsonConstants.SUMMARY_PARAMETER))) {
      return null;
    }
    NeoListNarrowing narrowing = NeoListContributors.listNarrowing(context);
    return narrowing.getPredicate() == null && NeoContributedCriteria.of(context) == null ? null
        : NeoListAggregateQuery.forParams(params, context).summaryResponse(narrowing);
  }

  /**
   * ANDs {@code predicate} onto an existing where clause.
   *
   * @param existing  the clause built so far; may be blank
   * @param predicate the predicate to add; may be blank
   * @return the combined clause, or whichever of the two is not blank
   */
  public static String and(String existing, String predicate) {
    if (StringUtils.isBlank(predicate)) {
      return existing;
    }
    if (StringUtils.isBlank(existing)) {
      return predicate;
    }
    return "(" + existing + ")" + HQL_AND + "(" + predicate + ")";
  }

  /**
   * The read predicate for a REST list {@code GET}, or {@code null} for anything else. A read by
   * id ({@link NeoContext#isReadById}: a path id or a query-string {@code id}) is skipped on
   * purpose: core resolves it with its own {@code id = :id} query and never applies the where
   * clause, so a handler that hides a row from it does so in {@code afterHandle}, gated on the
   * very same {@code isReadById}.
   *
   * @param context the REST read context; must not be {@code null}
   * @return the combined predicate, or {@code null} when not a list {@code GET} or none declared
   */
  static String forRestListGet(NeoContext context) {
    if (!"GET".equals(context.getHttpMethod()) || context.isReadById()) {
      return null;
    }
    return resolve(context, NeoExtensionChannel.REST_SINGLE);
  }

  /**
   * ANDs a parenthesised {@code predicate} onto {@code where} in place; a blank predicate is a
   * no-op. Unlike {@link #and}, the clause built so far is not re-parenthesised.
   *
   * @param where     the clause being built; may be empty
   * @param predicate the predicate to add; may be blank
   */
  static void appendAnd(StringBuilder where, String predicate) {
    if (StringUtils.isBlank(predicate)) {
      return;
    }
    if (where.length() > 0) {
      where.append(HQL_AND);
    }
    where.append("(").append(predicate).append(")");
  }

  /** Parenthesise and AND the non-blank predicates; {@code null} when there are none. */
  private static String join(List<String> predicates) {
    if (predicates == null || predicates.isEmpty()) {
      return null;
    }
    List<String> parts = new ArrayList<>(predicates.size());
    for (String predicate : predicates) {
      if (StringUtils.isNotBlank(predicate)) {
        parts.add("(" + predicate + ")");
      }
    }
    return parts.isEmpty() ? null : String.join(HQL_AND, parts);
  }
}
