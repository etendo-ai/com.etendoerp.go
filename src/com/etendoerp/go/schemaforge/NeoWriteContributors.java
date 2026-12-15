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
import java.util.List;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.base.weld.WeldUtils;
import org.openbravo.dal.service.OBDal;

/**
 * Runs the {@link NeoWriteContributor}s discovered by CDI around one REST write (ETP-6584); the only way shared NEO
 * code reaches them. Called by {@code NeoCrudHandler} for a single write and by {@code BatchService} for a batch
 * create, so both paths behave the same.
 *
 * <p><b>Who ends the transaction.</b> When a contribution {@linkplain NeoWriteContribution#needsTransaction needs
 * it} and no caller (a batch) owns the transaction, this runner claims it the way a batch does
 * ({@link BatchService#beginCallerOwnedTransaction}): the record write defers its commit, and so does
 * {@link NeoQuotaWriteGate}, which sees a caller-owned transaction and leaves it to this runner. A failed record
 * write, a refusal of {@link NeoWriteContribution#afterWrite} or an exception rolls everything back; otherwise the
 * runner commits once. Inside a batch it never commits nor rolls back: a refusal fails the operation and the batch
 * rolls back the whole set. A customization that commits on its own (an Etendo process) escapes this, as it escapes
 * a batch.</p>
 */
public final class NeoWriteContributors {

  private static final Logger log = LogManager.getLogger(NeoWriteContributors.class);

  private NeoWriteContributors() {
  }

  /**
   * Runs one write with every contributor that claims it.
   *
   * @param context the write context
   * @param write   the record write (preflight and customization pipeline included)
   * @return the response to send
   */
  static NeoResponse run(NeoContext context, Supplier<NeoResponse> write) {
    if (!isRecordWrite(context)) {
      return write.get();
    }
    return run(discover(), context, write, BatchService.callerOwnsTransaction());
  }

  /**
   * The contributors CDI discovers; none without a CDI container (a plain unit test of a caller), where there is
   * nothing to discover and the write runs as before. Production always runs inside Weld.
   */
  static List<NeoWriteContributor> discover() {
    if (WeldUtils.getStaticInstanceBeanManager() == null) {
      return List.of();
    }
    return WeldUtils.getInstances(NeoWriteContributor.class);
  }

  static NeoResponse run(Iterable<NeoWriteContributor> contributors, NeoContext context,
      Supplier<NeoResponse> write, boolean callerOwnsTransaction) {
    List<NeoWriteContribution> claimed = new ArrayList<>();
    for (NeoWriteContributor contributor : contributors) {
      NeoWriteContribution contribution = contributor.claim(context);
      if (contribution != null) {
        claimed.add(contribution);
      }
    }
    if (claimed.isEmpty()) {
      return write.get();
    }
    for (NeoWriteContribution contribution : claimed) {
      NeoResponse refusal = contribution.beforeWrite(context);
      if (refusal != null) {
        return refusal;
      }
    }
    boolean owns = !callerOwnsTransaction && claimed.stream().anyMatch(NeoWriteContribution::needsTransaction);
    return owns ? runOwning(claimed, context, write) : runWithin(claimed, context, write);
  }

  /** The write and its contributions in a transaction somebody else ends (a batch, or core's own commit). */
  private static NeoResponse runWithin(List<NeoWriteContribution> claimed, NeoContext context,
      Supplier<NeoResponse> write) {
    NeoResponse response = write.get();
    if (!isSuccess(response)) {
      return response;
    }
    NeoResponse refusal = afterWrite(claimed, context, response);
    return refusal != null ? refusal : enrich(claimed, context, response);
  }

  /** The write and its contributions in a transaction this runner owns: one commit, or one rollback. */
  private static NeoResponse runOwning(List<NeoWriteContribution> claimed, NeoContext context,
      Supplier<NeoResponse> write) {
    boolean ended = false;
    BatchService.beginCallerOwnedTransaction();
    try {
      NeoResponse response = write.get();
      if (!isSuccess(response)) {
        return response;
      }
      NeoResponse refusal = afterWrite(claimed, context, response);
      if (refusal != null) {
        return refusal;
      }
      NeoResponse enriched = enrich(claimed, context, response);
      BatchService.endCallerOwnedTransaction();
      ended = true;
      try {
        OBDal.getInstance().commitAndClose();
      } catch (RuntimeException e) {
        // A deferred constraint, say: nothing was saved; classified (and rolled back) like any write failure.
        return NeoErrorResponses.fromException(e, context.getHttpMethod(),
            "Write with contributions on " + context.getSpecName() + "/" + context.getEntityName(), null);
      }
      return enriched;
    } finally {
      if (!ended) {
        BatchService.endCallerOwnedTransaction();
        rollbackQuietly();
      }
    }
  }

  private static NeoResponse afterWrite(List<NeoWriteContribution> claimed, NeoContext context,
      NeoResponse response) {
    String recordId = recordIdOf(context, response);
    for (NeoWriteContribution contribution : claimed) {
      NeoResponse refusal = contribution.afterWrite(context, recordId);
      if (refusal != null) {
        return refusal;
      }
    }
    return null;
  }

  private static NeoResponse enrich(List<NeoWriteContribution> claimed, NeoContext context,
      NeoResponse response) {
    NeoResponse current = response;
    for (NeoWriteContribution contribution : claimed) {
      current = contribution.enrich(context, current);
    }
    return current;
  }

  private static void rollbackQuietly() {
    try {
      OBDal.getInstance().rollbackAndClose();
    } catch (RuntimeException e) {
      log.debug("Rollback of a write with contributions failed: {}", e.getMessage());
    }
  }

  private static boolean isRecordWrite(NeoContext context) {
    if (context == null || context.getRequestBody() == null) {
      return false;
    }
    String method = context.getHttpMethod();
    return "POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method);
  }

  static boolean isSuccess(NeoResponse response) {
    return response != null && response.getHttpStatus() >= 200 && response.getHttpStatus() < 300;
  }

  /**
   * The id of the written record: the request's record id (an update), else the id of the record the response
   * echoes ({@code response.data[0].id} or {@code response.data.id}).
   */
  static String recordIdOf(NeoContext context, NeoResponse response) {
    if (context.getRecordId() != null) {
      return context.getRecordId();
    }
    JSONObject body = response == null ? null : response.getBody();
    JSONObject envelope = body == null ? null : body.optJSONObject("response");
    Object data = envelope == null ? null : envelope.opt("data");
    if (data instanceof JSONArray && ((JSONArray) data).length() > 0) {
      data = ((JSONArray) data).opt(0);
    }
    return data instanceof JSONObject ? ((JSONObject) data).optString("id", null) : null;
  }
}
