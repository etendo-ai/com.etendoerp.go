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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.openbravo.dal.service.OBDal;

/**
 * {@link NeoWriteContributors}: the repro of its own bug (ETP-6584). The runner-level cases (claim, refusals,
 * transaction ownership, after-commit actions) belong to tester-go.
 */
class NeoWriteContributorsTest {

  private static final String TRANSLATED = "The record cannot be saved: the warehouse is closed.";
  private static final String ON_ABORTED_SESSION = "@ETGO_SomeTriggerRefusal@";

  /**
   * A trigger refuses the record write. Core classifies the refusal on the session the DB error aborted, so its
   * AD message can only be read after a rollback. A plain write is rolled back before it is translated; a write
   * that carries custom fields runs in a transaction the runner owns, so the classification skips that rollback.
   * The runner must then roll back and translate again, so both answer the same text.
   */
  @Test
  void aTriggerRefusalReadsTheSameWithAndWithoutCustomFields() throws Exception {
    AtomicBoolean rolledBack = new AtomicBoolean();
    OBDal dal = mock(OBDal.class);
    doAnswer(inv -> {
      rolledBack.set(true);
      return null;
    }).when(dal).rollbackAndClose();
    try (MockedStatic<OBDal> obDal = mockStatic(OBDal.class);
         MockedStatic<NeoErrorResponses> errors = mockStatic(NeoErrorResponses.class)) {
      obDal.when(OBDal::getInstance).thenReturn(dal);
      // The AD message is readable only once the aborted session is rolled back.
      errors.when(() -> NeoErrorResponses.retranslateBatchFailure(any())).thenAnswer(inv -> {
        if (rolledBack.get()) {
          ((JSONObject) inv.getArgument(0)).getJSONObject("error").put("message", TRANSLATED);
        }
        return null;
      });
      // Core's write path: it rolls back and translates itself unless a caller owns the transaction.
      Supplier<NeoResponse> write = () -> refusal(BatchService.callerOwnsTransaction() ? ON_ABORTED_SESSION
          : TRANSLATED);
      NeoContext context = mock(NeoContext.class);

      NeoResponse plain = NeoWriteContributors.run(List.of(), context, write, false);
      NeoResponse withCustomFields = NeoWriteContributors.run(List.of(ctx -> () -> true), context, write, false);

      assertEquals(422, withCustomFields.getHttpStatus());
      assertEquals(messageOf(plain), messageOf(withCustomFields));
      assertTrue(rolledBack.get(), "the owned transaction is rolled back");
    }
  }

  private static NeoResponse refusal(String message) {
    try {
      return NeoResponse.error(422, new JSONObject().put("error",
          new JSONObject().put("message", message).put("status", 422)));
    } catch (org.codehaus.jettison.json.JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String messageOf(NeoResponse response) throws Exception {
    return response.getBody().getJSONObject("error").getString("message");
  }
}
