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

import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_EXTRACTED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_HEADER;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_INDEX;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_LINES;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_MATCHED_BY;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_PRODUCT;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_STATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_TAX_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_VENDOR;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.MATCHED_EXACT;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.MATCHED_HISTORY;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_NEW;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.model.common.businesspartner.BusinessPartner;

import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.ocr.InboxExistingRecords;
import com.etendoerp.go.schemaforge.ocr.TaxIdNormalizer;

/**
 * ETP-6843 — after a confirmation that CREATED a vendor, the other pending documents of the same
 * supplier still say {@code new}: they were matched before the vendor existed. This brings them up to
 * date, once the confirmation is committed, so the person who has one of them open (or opens it later)
 * finds the vendor linked, and the products that now exist, instead of a vendor and products to create
 * a second time. {@link InvoiceInboxConfirmRematch} remains the safety net for the ones nobody reopens.
 *
 * <p>A sibling is a document of the SAME client, not the confirmed one, still editable (pending
 * review, ready or in error, never processing, confirmed or discarded), whose extracted tax id is the
 * created vendor's, in an organization the vendor is visible to and the user can write. Each one is
 * a unit of its own: its row is locked {@code FOR UPDATE SKIP LOCKED} (a row somebody is editing or
 * confirming is left alone, its own confirmation will check), corrected through the review panel's
 * edit path ({@link InvoiceInboxApply#applyCorrection}, which recomputes taxes and duplicates, moves
 * the {@code updated} token and the summary columns, and keeps a {@code READY} document {@code READY}
 * while it still validates) and committed; a failure is logged and the next
 * one goes on. Nothing here can fail or undo the confirmed document, which is already committed.</p>
 *
 * <p>Only a vendor the matcher decided is touched: one the person created or chose (the vendor block
 * says {@code userCreated} or is not {@code new}) is theirs. The lines whose product is still {@code new}
 * (and not created on purpose) are matched again, but only a confident answer is stored: the product
 * the vendor's history books the printed text to, or the one product of that exact name. Never a
 * similarity; anything else stays {@code new} for the confirmation's own check.</p>
 */
final class InvoiceInboxSiblingRelink {

  private static final Logger log = LogManager.getLogger(InvoiceInboxSiblingRelink.class);
  private static final String BY_TAX_ID = "taxId";
  private static final String P_ID = "id";
  private static final String P_CLIENT = "client";
  private static final String LOCK_SQL = "SELECT 1 FROM etgo_incoming_document WHERE"
      + " etgo_incoming_document_id = :" + P_ID + " AND ad_client_id = :" + P_CLIENT
      + " FOR UPDATE SKIP LOCKED";

  private InvoiceInboxSiblingRelink() {
  }

  /**
   * Re-links the pending siblings of a vendor a confirmation just created. Never throws.
   *
   * @param confirmedRowId the confirmed row (left out)
   * @param clientId       the tenant: no row of another client is ever read
   * @param vendorId       the vendor the confirmation created, {@code null} when it created none
   */
  static void afterConfirm(String confirmedRowId, String clientId, String vendorId) {
    if (vendorId == null) {
      return;
    }
    OBContext.setAdminMode(true);
    try {
      relinkAll(confirmedRowId, clientId, vendorId);
    } catch (RuntimeException e) {
      log.warn("Inbox confirm {}: the pending documents of the new vendor could not be re-linked: {}",
          confirmedRowId, e.getMessage());
      rollbackQuietly();
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private static void relinkAll(String confirmedRowId, String clientId, String vendorId) {
    BusinessPartner vendor = OBDal.getInstance().get(BusinessPartner.class, vendorId);
    String taxId = vendor == null ? "" : TaxIdNormalizer.clean(vendor.getTaxID());
    if (taxId.length() < InboxExistingRecords.MIN_TAX_ID_LENGTH) {
      return;
    }
    String vendorOrg = vendor.getOrganization().getId();
    List<String> siblings = siblingIds(confirmedRowId, clientId, taxId);
    OBDal.getInstance().rollbackAndClose();
    int relinked = 0;
    for (String id : siblings) {
      relinked += relinkOne(id, clientId, vendorId, vendorOrg, taxId) ? 1 : 0;
    }
    if (!siblings.isEmpty()) {
      log.info("Inbox confirm {}: {} of {} pending documents of the new vendor were re-linked",
          confirmedRowId, relinked, siblings.size());
    }
  }

  /** The candidate rows: the client's, with the vendor's tax id (any spelling), in a state that can be edited. */
  private static List<String> siblingIds(String confirmedRowId, String clientId, String taxId) {
    OBQuery<IncomingDocument> query = OBDal.getInstance().createQuery(IncomingDocument.class,
        "as d where d.client.id = :client and d.id <> :self and d.status in (:statuses)"
            + " and " + TaxIdNormalizer.cleanedExpression("d.extractedTaxID")
            + " in (:spellings) order by d.creationDate");
    query.setNamedParameter(P_CLIENT, clientId);
    query.setNamedParameter("self", confirmedRowId);
    query.setNamedParameter("statuses", Set.of("PENDING_REVIEW", "READY", "ERROR"));
    query.setNamedParameter("spellings", TaxIdNormalizer.variants(taxId));
    List<String> ids = new ArrayList<>();
    for (IncomingDocument row : query.list()) {
      ids.add(row.getId());
    }
    return ids;
  }

  /** One sibling, in its own transaction; returns whether it was re-linked. */
  private static boolean relinkOne(String id, String clientId, String vendorId, String vendorOrg,
      String taxId) {
    try {
      boolean changed = lockAndCorrect(id, clientId, vendorId, vendorOrg, taxId);
      OBDal.getInstance().commitAndClose();
      return changed;
    } catch (RuntimeException | JSONException e) {
      log.warn("Inbox confirm: the pending document {} could not be re-linked to the new vendor: {}",
          id, e.getMessage());
      rollbackQuietly();
      return false;
    }
  }

  private static boolean lockAndCorrect(String id, String clientId, String vendorId,
      String vendorOrg, String taxId) throws JSONException {
    Object locked = OBDal.getInstance().getSession().createNativeQuery(LOCK_SQL)
        .setParameter(P_ID, id).setParameter(P_CLIENT, clientId).uniqueResult();
    if (locked == null) {
      return false;
    }
    IncomingDocument row = OBDal.getInstance().get(IncomingDocument.class, id);
    OBDal.getInstance().refresh(row);
    if (!eligible(row, vendorOrg, taxId)) {
      return false;
    }
    InvoiceInboxApply.Corrected corrected = InvoiceInboxApply.applyCorrection(row,
        edit -> relink(edit, vendorId));
    if (corrected.refusal() != null) {
      throw new IllegalStateException("the corrected document cannot be stored");
    }
    return corrected.changed();
  }

  /**
   * Editable, not the user's own decision, in an organization the vendor reaches and the user can
   * write, and whose vendor is still the one the matcher read as new with this tax id.
   */
  private static boolean eligible(IncomingDocument row, String vendorOrg, String taxId)
      throws JSONException {
    if (!InvoiceInboxReview.isEditable(row.getStatus(), row.getErrorCode())
        || StringUtils.isBlank(row.getCurrentData())) {
      return false;
    }
    String orgId = row.getOrganization().getId();
    OBContext context = OBContext.getOBContext();
    if (!InvoiceInboxUploadEndpoint.isWritableOrganization(context, orgId)
        || !reaches(context, row, vendorOrg)) {
      return false;
    }
    JSONObject header = new JSONObject(row.getCurrentData()).optJSONObject(K_HEADER);
    JSONObject vendor = header == null ? null : header.optJSONObject(K_VENDOR);
    JSONObject extracted = vendor == null ? null : vendor.optJSONObject(K_EXTRACTED);
    return vendor != null && S_NEW.equals(vendor.optString(K_STATE, ""))
        && !vendor.optBoolean(InvoiceInboxApplyResolution.USER_CREATED, false)
        && extracted != null && TaxIdNormalizer.idsMatch(extracted.optString(K_TAX_ID, ""), taxId);
  }

  /** Whether the vendor, created in {@code vendorOrg}, is visible from the organization of the row. */
  private static boolean reaches(OBContext context, IncomingDocument row, String vendorOrg) {
    String orgId = row.getOrganization().getId();
    return vendorOrg.equals(orgId) || "0".equals(vendorOrg) || context
        .getOrganizationStructureProvider(row.getClient().getId()).getNaturalTree(orgId)
        .contains(vendorOrg);
  }

  /**
   * The vendor, then the lines still new, laid on the working copy; recompute and storage follow.
   * Only the confident answers of the matcher are stored (the product the vendor's history books the
   * printed text to, or the one product of that exact name): never a similarity, so a line it is not
   * sure about stays {@code new} for the confirmation's own check.
   */
  private static void relink(InvoiceInboxApply.Edit edit, String vendorId) throws JSONException {
    InvoiceInboxApply.editVendor(edit, new JSONObject()
        .put("op", InvoiceInboxApply.OP_SELECT_VENDOR).put(K_ID, vendorId));
    edit.vendor().put(K_MATCHED_BY, BY_TAX_ID);
    JSONArray lines = edit.document.optJSONArray(K_LINES);
    List<Integer> stale = InvoiceInboxProductRecheck.staleNewLines(lines);
    if (edit.lookups == null || stale.isEmpty()) {
      return;
    }
    Map<Integer, JSONObject> decisions = InvoiceInboxProductRecheck.confident(edit.lookups,
        vendorId, edit.row.getExtractedData(), lines, stale,
        Set.of(MATCHED_HISTORY, MATCHED_EXACT));
    for (Map.Entry<Integer, JSONObject> decision : decisions.entrySet()) {
      JSONObject line = lines.optJSONObject(decision.getKey());
      String productId = decision.getValue().optString(K_ID, "");
      if (edit.lookups.productById(productId).isEmpty()) {
        continue; // the product is not visible any more: the line stays as it is, the vendor is linked
      }
      // the same path as the confirmation's re-check (and the person's own pick): the product is read
      // again, a manual line is priced from the list; then the matcher's own reading is restored
      InvoiceInboxApplyResolution.selectProduct(edit, new JSONObject()
          .put("op", InvoiceInboxApply.OP_SELECT_PRODUCT).put(K_INDEX, line.getInt(K_INDEX))
          .put(K_ID, productId));
      line.getJSONObject(K_PRODUCT).put(K_MATCHED_BY,
          decision.getValue().optString(K_MATCHED_BY, ""));
    }
  }

  private static void rollbackQuietly() {
    try {
      OBDal.getInstance().rollbackAndClose();
    } catch (RuntimeException e) {
      log.debug("Inbox confirm: the rollback of a sibling re-link failed: {}", e.getMessage());
    }
  }
}
