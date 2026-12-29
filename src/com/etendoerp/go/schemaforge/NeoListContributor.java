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

import org.codehaus.jettison.json.JSONObject;

/**
 * A generic, CDI-discovered contribution to every NEO REST list {@code GET}, for features that apply to
 * any spec (they are not one entity's customization, so they cannot be a {@link NeoHandler}).
 *
 * <p>Implementations live in their feature package, are annotated {@code @Dependent} and are found with
 * {@code WeldUtils.getInstances}; shared code reaches them only through {@link NeoListContributors}. Every
 * method must decline cheaply ({@code null}, the response unchanged, or {@link NeoListNarrowing#none()}) for a
 * request it does not handle,
 * because they run for every list of every spec (and every {@code _distinct} or {@code _summary} fetch). An entity's own
 * {@link NeoHandler#listPage} always wins over a contributor's page.</p>
 */
public interface NeoListContributor {

  /**
   * The page this contributor takes over for a REST list {@code GET}.
   *
   * @param context       the REST list read context
   * @param readPredicate the entity's own read predicate over alias {@code e} (server built), or blank
   * @return the page, or {@code null} to decline
   * @throws IllegalArgumentException when a request parameter the contributor owns is invalid (answered 400)
   */
  default NeoListPage listPage(NeoContext context, String readPredicate) {
    return null;
  }

  /**
   * Enriches the response of a REST list {@code GET} after every hook ran.
   *
   * @param context  the REST list read context
   * @param response the response so far; may be {@code null}
   * @return the response to send: the same one (possibly mutated), a replacement, or an error
   */
  default NeoResponse enrichList(NeoContext context, NeoResponse response) {
    return response;
  }

  /**
   * Enriches the response of a REST read by id ({@code GET /<spec>/<entity>/<id>}) after every hook ran
   * (ETP-6584). Like {@link #enrichList}, it must decline cheaply for a request it does not handle.
   *
   * @param context  the REST read-by-id context
   * @param response the response so far; may be {@code null}
   * @return the response to send: the same one (possibly mutated), a replacement, or an error
   */
  default NeoResponse enrichRead(NeoContext context, NeoResponse response) {
    return response;
  }

  /**
   * The narrowing this contributor adds to every read over the list's filtered set other than the page itself:
   * a REST {@code ?_distinct=<field>} value fetch (ETP-6832), a {@code _summary} fetch and the whole-set
   * aggregates a customization runs over the list ({@link NeoListAggregateQuery#groupBy}, ETP-6833). Those reads
   * already apply core's criteria, tab where clause and read predicate; a contributor that narrows the list page
   * ({@link #listPage}) by its own parameters must narrow them the same way, or the values and totals cover rows
   * the list does not show. Like the other methods it must decline cheaply ({@link NeoListNarrowing#none()}) for
   * a request it does not handle.
   *
   * @param context the list read context ({@code _distinct}, {@code _summary} or the list GET itself)
   * @return the narrowing; never {@code null}
   * @throws NeoRefusalException when a parameter the contributor owns is refused; the read answers it as is
   */
  default NeoListNarrowing listNarrowing(NeoContext context) {
    return NeoListNarrowing.none();
  }

  /**
   * The key of the conditions this contributor serves inside the {@code criteria} tree (ETP-6828): a leaf
   * {@code {"<key>": {...}}}, at any depth and with no other member, so it can be ORed with native conditions
   * ({@link NeoContributedCriteria}). A contributor that serves them must also take the list page over
   * ({@link #listPage}), since core cannot fetch it.
   *
   * @return the key, or {@code null} when this contributor serves none
   */
  default String criteriaKey() {
    return null;
  }

  /**
   * The predicate of one leaf of {@link #criteriaKey()}. It runs before any hook of a {@code _distinct} fetch, so it
   * must check by itself that the request may use the condition.
   *
   * @param context   the list read context
   * @param condition the leaf's value
   * @param index     zero-based position of the leaf among the contributed ones of this read
   * @return the server-side constant predicate over alias {@code e} and its binds, whose names must be unique per
   *     {@code index} and different from those of {@link #listPage} and {@link #listNarrowing}, unless they carry the
   *     same value
   * @throws NeoRefusalException when the condition is refused; the read answers it as is
   */
  default NeoListNarrowing criteriaPredicate(NeoContext context, JSONObject condition, int index) {
    throw new UnsupportedOperationException("No criteria conditions served");
  }
}
