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

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * An extra HQL predicate over alias {@code e} and the named parameters it binds, ANDed onto a list's filtered
 * set by a query that is not the list page itself (ETP-6832: the {@code _distinct} value fetch). The predicate is
 * a server-side constant; every request value travels in the parameters, never in the text (ETP-6712).
 */
public final class NeoListNarrowing {

  private static final NeoListNarrowing NONE = new NeoListNarrowing(null, Map.of());

  private final String predicate;
  private final Map<String, Object> params;

  private NeoListNarrowing(String predicate, Map<String, Object> params) {
    this.predicate = predicate;
    this.params = params;
  }

  /**
   * A narrowing by one predicate.
   *
   * @param predicate a server-side constant HQL predicate over {@code e}; blank means no narrowing
   * @param params    the named parameters the predicate references, or {@code null}; their names must not start
   *                  with core's {@code alias_} nor be one of OBQuery's {@code _dal_*} names
   * @return the narrowing; {@link #none()} for a blank predicate
   */
  public static NeoListNarrowing of(String predicate, Map<String, Object> params) {
    if (predicate == null || predicate.isBlank()) {
      return NONE;
    }
    return new NeoListNarrowing(predicate,
        params == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(params)));
  }

  /** @return the narrowing that leaves the set as it is */
  public static NeoListNarrowing none() {
    return NONE;
  }

  /**
   * Both narrowings at once: the predicates ANDed, the parameters merged.
   *
   * @param other the other narrowing; {@code null} is {@link #none()}
   * @return the combined narrowing
   * @throws IllegalStateException when both bind the same parameter name, which would silently rebind one of them
   */
  public NeoListNarrowing and(NeoListNarrowing other) {
    if (other == null || other.predicate == null) {
      return this;
    }
    if (predicate == null) {
      return other;
    }
    Map<String, Object> merged = new LinkedHashMap<>(params);
    for (Map.Entry<String, Object> entry : other.params.entrySet()) {
      if (merged.putIfAbsent(entry.getKey(), entry.getValue()) != null) {
        throw new IllegalStateException("Duplicate list narrowing parameter: " + entry.getKey());
      }
    }
    return new NeoListNarrowing("(" + predicate + ") and (" + other.predicate + ")",
        Collections.unmodifiableMap(merged));
  }

  /** @return the predicate, or {@code null} when this narrowing leaves the set as it is */
  public String getPredicate() {
    return predicate;
  }

  /** @return the named parameters of the predicate; never {@code null} */
  public Map<String, Object> getParams() {
    return params;
  }
}
