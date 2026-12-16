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
 * What one {@link NeoWriteContributor} does around one claimed write. Run by {@link NeoWriteContributors}, which
 * makes the record write and every contribution one transaction when any contribution
 * {@link #needsTransaction() needs it}: a refusal of {@link #afterWrite} rolls the record back too.
 */
public interface NeoWriteContribution {

  /**
   * Whether this contribution writes rows of its own, so the record write and {@link #afterWrite} must commit or
   * roll back together. Asked after every {@link #beforeWrite}, which may lower it when there is nothing to protect.
   *
   * @return {@code true} when the runner must own the transaction (unless a batch already does)
   */
  boolean needsTransaction();

  /**
   * Checks the request before anything is written.
   *
   * @param context the write context
   * @return a refusal to answer instead of writing, or {@code null}
   */
  default NeoResponse beforeWrite(NeoContext context) {
    return null;
  }

  /**
   * Writes the contribution's own rows once the record write succeeded, in the same transaction.
   *
   * @param context  the write context
   * @param recordId the id of the written record
   * @return a refusal (the whole write is rolled back), or {@code null}
   */
  default NeoResponse afterWrite(NeoContext context, String recordId) {
    return null;
  }

  /**
   * Enriches the successful response, before the commit.
   *
   * @param context  the write context
   * @param response the response so far
   * @return the response to send
   */
  default NeoResponse enrich(NeoContext context, NeoResponse response) {
    return response;
  }
}
