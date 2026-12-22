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

/** Runs the {@link NeoListContributor}s discovered by CDI; the only way shared NEO code reaches them. */
public final class NeoListContributors {

  private NeoListContributors() {
  }

  /** The first contributor page for this list, or {@code null} when every contributor declines. */
  static NeoListPage listPage(NeoContext context, String readPredicate) {
    return listPage(NeoContributorDiscovery.instances(NeoListContributor.class), context, readPredicate);
  }

  static NeoListPage listPage(Iterable<NeoListContributor> contributors, NeoContext context,
      String readPredicate) {
    for (NeoListContributor contributor : contributors) {
      NeoListPage page = contributor.listPage(context, readPredicate);
      if (page != null) {
        return page;
      }
    }
    return null;
  }

  /** The list response after every contributor enriched it, in discovery order. */
  static NeoResponse enrichList(NeoContext context, NeoResponse response) {
    return enrichList(NeoContributorDiscovery.instances(NeoListContributor.class), context, response);
  }

  static NeoResponse enrichList(Iterable<NeoListContributor> contributors, NeoContext context,
      NeoResponse response) {
    NeoResponse current = response;
    for (NeoListContributor contributor : contributors) {
      current = contributor.enrichList(context, current);
    }
    return current;
  }

  /** The read-by-id response after every contributor enriched it, in discovery order (ETP-6584). */
  static NeoResponse enrichRead(NeoContext context, NeoResponse response) {
    return enrichRead(NeoContributorDiscovery.instances(NeoListContributor.class), context, response);
  }

  static NeoResponse enrichRead(Iterable<NeoListContributor> contributors, NeoContext context,
      NeoResponse response) {
    NeoResponse current = response;
    for (NeoListContributor contributor : contributors) {
      current = contributor.enrichRead(context, current);
    }
    return current;
  }

  /**
   * The narrowing of a read over the list's filtered set other than the page (a {@code _distinct} value fetch,
   * ETP-6832; a {@code _summary} fetch or a whole-set aggregate, ETP-6833): every contributor's, ANDed.
   *
   * @throws NeoRefusalException when a contributor refuses a parameter it owns
   */
  static NeoListNarrowing listNarrowing(NeoContext context) {
    return listNarrowing(NeoContributorDiscovery.instances(NeoListContributor.class), context);
  }

  static NeoListNarrowing listNarrowing(Iterable<NeoListContributor> contributors, NeoContext context) {
    NeoListNarrowing narrowing = NeoListNarrowing.none();
    for (NeoListContributor contributor : contributors) {
      narrowing = narrowing.and(contributor.listNarrowing(context));
    }
    return narrowing;
  }

  /**
   * The contributor that serves a criteria clause (ETP-6828): the clause is exactly
   * {@code {"<its criteriaKey>": {...}}}.
   *
   * @param clause one clause of a {@code criteria} tree
   * @return the contributor, or {@code null} for any other clause
   */
  static NeoListContributor criteriaOwner(JSONObject clause) {
    if (clause.length() != 1) {
      return null;
    }
    String key = String.valueOf(clause.keys().next());
    if (!(clause.opt(key) instanceof JSONObject)) {
      return null;
    }
    for (NeoListContributor contributor : NeoContributorDiscovery.instances(NeoListContributor.class)) {
      if (key.equals(contributor.criteriaKey())) {
        return contributor;
      }
    }
    return null;
  }
}
