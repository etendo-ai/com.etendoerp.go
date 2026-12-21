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

/**
 * A generic, CDI-discovered contribution to every NEO REST list {@code GET}, for features that apply to
 * any spec (they are not one entity's customization, so they cannot be a {@link NeoHandler}).
 *
 * <p>Implementations live in their feature package, are annotated {@code @Dependent} and are found with
 * {@code WeldUtils.getInstances}; shared code reaches them only through {@link NeoListContributors}. Every
 * method must decline cheaply ({@code null}, the response unchanged, or {@link NeoListNarrowing#none()}) for a
 * request it does not handle,
 * because they run for every list of every spec (and every {@code _distinct} value fetch). An entity's own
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
   * The narrowing this contributor adds to a REST {@code ?_distinct=<field>} value fetch (ETP-6832), so the
   * values offered are those of the rows the list GET with the same parameters returns. The fetch already
   * applies core's criteria, tab where clause and read predicate; a contributor that narrows the list page
   * ({@link #listPage}) by its own parameters must narrow the values the same way. Like the other methods it
   * must decline cheaply ({@link NeoListNarrowing#none()}) for a request it does not handle.
   *
   * @param context the {@code _distinct} fetch context (a list read)
   * @return the narrowing; never {@code null}
   * @throws NeoRefusalException when a parameter the contributor owns is refused; the fetch answers it as is
   */
  default NeoListNarrowing distinctNarrowing(NeoContext context) {
    return NeoListNarrowing.none();
  }
}
