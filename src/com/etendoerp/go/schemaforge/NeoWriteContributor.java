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
 * A generic, CDI-discovered contribution to every NEO REST write ({@code POST}, {@code PUT}, {@code PATCH}) of a
 * record, single or inside a batch, for features that apply to any spec and write rows of their own together with
 * the record (ETP-6584: custom field values). Not one entity's customization, so not a {@link NeoHandler}.
 *
 * <p>Implementations live in their feature package, are annotated {@code @Dependent} and are found with
 * {@code WeldUtils.getInstances}; shared code reaches them only through {@link NeoWriteContributors}. A
 * contributor recognizes its request by <b>structure</b> (members of the body it owns, query parameters), never by
 * naming a spec or a table, and {@link #claim} must decline cheaply ({@code null}) for every other write, because it
 * runs for every write of every spec.</p>
 */
public interface NeoWriteContributor {

  /**
   * Claims a write: removes the members of the body this contributor owns (so the record write never sees them)
   * and returns what it will do around the write.
   *
   * @param context the write context; its body may be mutated
   * @return the contribution, or {@code null} to decline
   */
  NeoWriteContribution claim(NeoContext context);
}
