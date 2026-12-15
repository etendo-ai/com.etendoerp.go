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

import org.openbravo.base.weld.WeldUtils;

/** Runs the {@link NeoListContributor}s discovered by CDI; the only way shared NEO code reaches them. */
public final class NeoListContributors {

  private NeoListContributors() {
  }

  /** The first contributor page for this list, or {@code null} when every contributor declines. */
  static NeoListPage listPage(NeoContext context, String readPredicate) {
    return listPage(WeldUtils.getInstances(NeoListContributor.class), context, readPredicate);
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
    return enrichList(WeldUtils.getInstances(NeoListContributor.class), context, response);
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
    return enrichRead(WeldUtils.getInstances(NeoListContributor.class), context, response);
  }

  static NeoResponse enrichRead(Iterable<NeoListContributor> contributors, NeoContext context,
      NeoResponse response) {
    NeoResponse current = response;
    for (NeoListContributor contributor : contributors) {
      current = contributor.enrichRead(context, current);
    }
    return current;
  }
}
