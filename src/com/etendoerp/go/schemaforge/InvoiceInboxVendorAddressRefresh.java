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

import static com.etendoerp.go.schemaforge.ocr.InboxDocument.A_KIND_NOT_BILL_TO;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.A_KIND_NO_LOCATION;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ADDRESS_CREATABLE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ADDRESS_DRAFT;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ADDRESS_MISSING_KIND;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ADDRESS_STATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_EXTRACTED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_HEADER;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_LOCATION_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_STATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_VENDOR;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_LINKED;

import java.util.Objects;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;

import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.ocr.InboxAddressDraft;
import com.etendoerp.go.schemaforge.ocr.InboxTaxIdKey;
import com.etendoerp.go.schemaforge.ocr.OcrLookups;

/**
 * The address of a LINKED vendor, kept equal to what the vendor has NOW (ETP-6843 CP-01). The document
 * stores once {@code vendor.addressState} / {@code vendor.locationId} (read when the vendor was
 * linked); a vendor that got its bill-to address afterwards, in Contacts, stayed {@code MISSING} in the
 * document and the invoice stayed blocked. The rule of the address is that of
 * {@link OcrLookups#vendorAddress} (the active bill-to location of the vendor, with the client and
 * organization filters of the tenant lookups), asked again here.
 *
 * <p>{@link #sync} is the one rule, on the vendor block of a document in memory: the stamp follows the
 * live address, and a vendor that has NO active location at all (told apart from one whose locations
 * are none a bill-to one, {@link OcrLookups#vendorHasActiveLocation}) keeps the
 * {@code vendor.addressDraft} the person reviews and the confirmation creates the location from (an
 * existing draft is never overwritten: it may hold the person's edits; one that no longer applies is
 * dropped). It is used in two ways:</p>
 * <ul>
 *   <li><b>Read</b> ({@link #overlay}): the review answer shows the live values, in memory only, and adds
 *       the read-time keys {@code addressCreatable} and {@code addressMissingKind}. The review read never
 *       writes.</li>
 *   <li><b>Write</b> ({@link #refresh}, {@link #refreshLocked}): the edit paths (apply, selectVendor, a
 *       re-pick of the linked vendor), mark-reviewed and the confirmation store the result through
 *       {@link InvoiceInboxApply#applyCorrection} (same recompute, verdict, status and summary columns as a
 *       person's edit; never marks {@code ADJUSTED}; a {@code READY} document stays {@code READY} while it
 *       validates). Only the document's own stamp and draft are written, never master data.</li>
 * </ul>
 * The verdict itself does not trust the stamp at all: see {@link InvoiceInboxLiveChecks}.
 *
 * <p>Total: a lookup that cannot be made is {@code UNKNOWN} and changes nothing.</p>
 */
final class InvoiceInboxVendorAddressRefresh {

  private static final Logger log = LogManager.getLogger(InvoiceInboxVendorAddressRefresh.class);
  private static final OcrLookups.Address UNKNOWN = new OcrLookups.Address(
      OcrLookups.AddressState.UNKNOWN, null);

  /**
   * What {@link #sync} did.
   *
   * @param changed      whether the vendor block changed (stamp or draft)
   * @param stampChanged whether the address state or location changed (what depends on the address
   *                     must be recomputed)
   * @param kind         {@code noLocation} / {@code notBillTo} while the vendor has no bill-to
   *                     address, {@code null} when it has one or it could not be read
   */
  record Sync(boolean changed, boolean stampChanged, String kind) {
  }

  /** The kind of the creation lock of the address of an existing vendor (ETP-6843 CP-01). */
  static final String LOCK_KIND = "vendor-address";

  private InvoiceInboxVendorAddressRefresh() {
  }

  /**
   * Takes, BEFORE the confirmation writes anything, the lock that serializes the creation of the address
   * of an existing vendor, when this document may need it: a linked vendor whose stored stamp or live
   * address is {@code MISSING}. Two confirmations of two documents of the same address-less vendor
   * otherwise deadlock: the second one writes its row (its vendor foreign key takes a share lock on
   * the vendor) and only then waits for the lock, while the first one cannot commit (the deferred
   * recompute of the vendor needs that row lock). Taken first, the second one waits holding nothing and,
   * once the first one committed, finds its address. The lock is re-entrant, so the later take of
   * {@code planLinkedAddress} costs nothing. Lock order of a confirmation: this one first when the
   * document already links the vendor (the case of this method); when the rematch finds the vendor in
   * the catalog instead ({@code InvoiceInboxConfirmRematch.plan}), the new-vendor key, then the read
   * of the vendor, then this lock for the vendor found, then the product keys (sorted). A lock is only
   * ever taken before the confirmation writes a row that references the vendor.
   *
   * @param row      the locked inbox row
   * @param document the stored document
   * @param lookups  the lookups of the document type, may be empty
   */
  static void lockIfAddressless(IncomingDocument row, JSONObject document,
      Optional<OcrLookups> lookups) {
    JSONObject vendor = linkedVendor(document);
    if (vendor == null || row.getClient() == null) {
      return;
    }
    String vendorId = vendor.optString(K_ID, "");
    boolean stored = OcrLookups.AddressState.MISSING.name().equals(
        vendor.optString(K_ADDRESS_STATE, ""));
    if (stored || live(vendorId, lookups).state() == OcrLookups.AddressState.MISSING) {
      InvoiceInboxCreationLock.take(LOCK_KIND, row.getClient().getId(), vendorId);
    }
  }

  /** The lookups as given, an empty one for a caller that passes none (the callers are tolerant, never null-throwing). */
  private static Optional<OcrLookups> orEmpty(Optional<OcrLookups> lookups) {
    return Objects.requireNonNullElse(lookups, Optional.empty());
  }

  /**
   * The vendor's address read now.
   *
   * @param vendorId the vendor id
   * @param lookups  the lookups of the document type, may be empty
   * @return the address; {@code UNKNOWN} when it cannot be read (no lookups, no vendor id, a failure)
   */
  static OcrLookups.Address live(String vendorId, Optional<OcrLookups> lookups) {
    if (StringUtils.isBlank(vendorId) || orEmpty(lookups).isEmpty()) {
      return UNKNOWN;
    }
    try {
      OBContext.setAdminMode(true);
      try {
        OcrLookups.Address address = lookups.get().vendorAddress(vendorId);
        return address == null ? UNKNOWN : address;
      } finally {
        OBContext.restorePreviousMode();
      }
    } catch (RuntimeException e) {
      log.warn("Invoice inbox vendor address lookup failed: {}", e.getClass().getSimpleName());
      return UNKNOWN;
    }
  }

  /**
   * Whether the vendor has any active location, whatever its flags; {@code true} (the safe answer:
   * nothing is created) when it cannot be asked.
   */
  static boolean hasActiveLocation(String vendorId, Optional<OcrLookups> lookups) {
    if (StringUtils.isBlank(vendorId) || orEmpty(lookups).isEmpty()) {
      return true;
    }
    try {
      OBContext.setAdminMode(true);
      try {
        return lookups.get().vendorHasActiveLocation(vendorId);
      } finally {
        OBContext.restorePreviousMode();
      }
    } catch (RuntimeException e) {
      log.warn("Invoice inbox vendor locations lookup failed: {}", e.getClass().getSimpleName());
      return true;
    }
  }

  /**
   * THE rule of who may be given an address from the inbox (ETP-6843 CP-01): the user may write in the
   * organization of the vendor, as {@code InvoiceInboxUploadEndpoint.isWritableOrganization} says (never
   * {@code *}, never one outside the role). The Contacts handler stores the new location in the vendor's
   * organization, in admin mode. Used by the review (draft offered, {@code addressCreatable}), the live
   * check, the {@code linkedVendorAddress} edit and the confirmation, so the form is never offered for
   * what the confirmation would refuse. {@code false} when the vendor cannot be read.
   *
   * @param vendorId the vendor id
   * @return whether the address of the vendor may be created from the inbox
   */
  static boolean vendorWritable(String vendorId) {
    if (StringUtils.isBlank(vendorId)) {
      return false;
    }
    org.openbravo.model.common.businesspartner.BusinessPartner partner =
        org.openbravo.dal.service.OBDal.getInstance().get(
            org.openbravo.model.common.businesspartner.BusinessPartner.class, vendorId);
    return partner != null && InvoiceInboxUploadEndpoint.isWritableOrganization(
        OBContext.getOBContext(), partner.getOrganization().getId());
  }

  /**
   * Whether the address of the vendor may be created from the inbox ({@link #vendorWritable} through the
   * lookups, in admin mode). {@code false} when it cannot be asked: nothing is offered.
   */
  static boolean creatable(String vendorId, Optional<OcrLookups> lookups) {
    if (StringUtils.isBlank(vendorId) || orEmpty(lookups).isEmpty()) {
      return false;
    }
    try {
      OBContext.setAdminMode(true);
      try {
        return lookups.get().vendorOrganizationWritable(vendorId);
      } finally {
        OBContext.restorePreviousMode();
      }
    } catch (RuntimeException e) {
      log.warn("Invoice inbox vendor organization lookup failed: {}", e.getClass().getSimpleName());
      return false;
    }
  }

  /** The linked vendor block of a document, {@code null} when the vendor is not linked. */
  static JSONObject linkedVendor(JSONObject document) {
    JSONObject header = document == null ? null : document.optJSONObject(K_HEADER);
    JSONObject vendor = header == null ? null : header.optJSONObject(K_VENDOR);
    return vendor != null && S_LINKED.equals(vendor.optString(K_STATE, "")) ? vendor : null;
  }

  /**
   * Whether the stored stamp of a linked vendor differs from the address read now: another state, or
   * another location. Never for an {@code UNKNOWN} reading (nothing is known to say it changed).
   */
  static boolean isStale(JSONObject vendor, OcrLookups.Address live) {
    if (vendor == null || live.state() == OcrLookups.AddressState.UNKNOWN) {
      return false;
    }
    return !live.state().name().equals(vendor.optString(K_ADDRESS_STATE, ""))
        || !Objects.equals(storedLocation(vendor), liveLocation(live));
  }

  private static String storedLocation(JSONObject vendor) {
    return vendor.isNull(K_LOCATION_ID) ? null
        : StringUtils.defaultIfBlank(vendor.optString(K_LOCATION_ID, ""), null);
  }

  private static String liveLocation(OcrLookups.Address live) {
    return live.state() == OcrLookups.AddressState.PRESENT
        ? StringUtils.defaultIfBlank(live.locationId(), null) : null;
  }

  /**
   * Brings the stamp and the draft of a LINKED vendor block in line with what the vendor has now,
   * in memory.
   *
   * @param vendor  the linked vendor block of a document
   * @param lookups the lookups of the document type, may be empty
   * @return what changed and why the vendor has no usable address, if so
   * @throws JSONException when the block cannot be written
   */
  static Sync sync(JSONObject vendor, Optional<OcrLookups> lookups) throws JSONException {
    String vendorId = vendor.optString(K_ID, "");
    OcrLookups.Address live = live(vendorId, lookups);
    if (live.state() == OcrLookups.AddressState.UNKNOWN) {
      return new Sync(false, false, null);
    }
    boolean stamp = isStale(vendor, live);
    if (stamp) {
      vendor.put(K_ADDRESS_STATE, live.state().name()).put(K_LOCATION_ID,
          liveLocation(live) == null ? JSONObject.NULL : liveLocation(live));
    }
    String kind = null;
    if (live.state() == OcrLookups.AddressState.MISSING) {
      kind = hasActiveLocation(vendorId, lookups) ? A_KIND_NOT_BILL_TO : A_KIND_NO_LOCATION;
    }
    boolean draft;
    if (A_KIND_NO_LOCATION.equals(kind) && creatable(vendorId, lookups)) {
      draft = offerDraft(vendor);
    } else {
      // an address now exists, the vendor has locations (none bill-to), or its organization cannot be
      // written by the user: nothing is created for it
      draft = vendor.remove(K_ADDRESS_DRAFT) != null;
    }
    return new Sync(stamp || draft, stamp, kind);
  }

  /** Puts the draft of the document's printed address when there is none and there is one to offer. */
  private static boolean offerDraft(JSONObject vendor) throws JSONException {
    JSONObject extracted = vendor.optJSONObject(K_EXTRACTED);
    if (vendor.optJSONObject(K_ADDRESS_DRAFT) != null || !InboxAddressDraft.usable(extracted)) {
      return false;
    }
    vendor.put(K_ADDRESS_DRAFT, InboxAddressDraft.from(extracted,
        InvoiceInboxLiveChecks.structuredEnabled()));
    return true;
  }

  /**
   * The review read: the live values of the linked vendor's address in the document being answered
   * (never stored: the read writes nothing), plus {@code vendor.addressMissingKind}
   * ({@code noLocation} / {@code notBillTo}, only while there is no bill-to address) and
   * {@code vendor.addressCreatable} (a boolean for every linked vendor: no location at all and a draft
   * to create it from). A failure changes nothing.
   *
   * @param document the document being answered
   * @param lookups  the lookups of the document type, may be empty
   */
  static void overlay(JSONObject document, Optional<OcrLookups> lookups) {
    overlayTaxIdKey(document, lookups);
    JSONObject vendor = linkedVendor(document);
    if (vendor == null) {
      return;
    }
    try {
      Sync sync = sync(vendor, lookups);
      vendor.remove(K_ADDRESS_MISSING_KIND);
      if (sync.kind() != null) {
        vendor.put(K_ADDRESS_MISSING_KIND, sync.kind());
      }
      vendor.put(K_ADDRESS_CREATABLE, A_KIND_NO_LOCATION.equals(sync.kind())
          && vendor.optJSONObject(K_ADDRESS_DRAFT) != null);
    } catch (JSONException | RuntimeException e) {
      log.warn("Invoice inbox vendor address overlay failed: {}", e.getClass().getSimpleName());
    }
  }

  /**
   * ETP-6843: a document stored before the tax id key existed answers the review with the suggestion in
   * {@code vendor.extracted.taxIdKey}, in memory only (the read writes nothing), so the form always has
   * a key to show for a vendor to create.
   */
  private static void overlayTaxIdKey(JSONObject document, Optional<OcrLookups> lookups) {
    JSONObject header = document == null ? null : document.optJSONObject("header");
    JSONObject vendor = header == null ? null : header.optJSONObject("vendor");
    JSONObject extracted = vendor == null ? null : vendor.optJSONObject("extracted");
    if (extracted == null || !"new".equals(vendor.optString("state", ""))
        || extracted.has(InboxTaxIdKey.KEY)) {
      return;
    }
    try {
      InboxTaxIdKey.seed(orEmpty(lookups).orElse(null), extracted);
    } catch (JSONException | RuntimeException e) {
      log.warn("Invoice inbox tax id key overlay failed: {}", e.getClass().getSimpleName());
    }
  }

  /**
   * The body of the correction: {@link #sync} on the working copy, and, when the address state or
   * location changed, the vendor is marked as changed so the recompute asks again what depends on the
   * address (taxes, notice, duplicates). Changes nothing when everything is right or the address
   * cannot be read. Not a person's adjustment.
   *
   * @param edit the working copy
   * @return what {@link #sync} did, {@code null} when the vendor is not linked
   * @throws JSONException when the vendor block cannot be written
   */
  static Sync refresh(InvoiceInboxApply.Edit edit) throws JSONException {
    JSONObject vendor = linkedVendor(edit.document);
    if (vendor == null || edit.lookups == null) {
      return null;
    }
    Sync sync = sync(vendor, Optional.of(edit.lookups));
    if (sync.changed()) {
      edit.vendorChanged = edit.vendorChanged || sync.stampChanged();
      edit.changed(false);
    }
    return sync;
  }

  /**
   * As {@link #refresh} for a row the caller already holds locked (mark-reviewed, the confirmation),
   * stored through {@link InvoiceInboxApply#applyCorrection}. Only for a document in a state the
   * stamp matters to: waiting for the user, reviewed, or refused for a missing field; a failed
   * confirmation or an unreadable document keeps its reason. A failure is logged and ignored (the
   * verdict is live anyway).
   *
   * @param row the locked inbox row
   * @return {@code true} when the document was stored again
   */
  static boolean refreshLocked(IncomingDocument row) {
    try {
      if (!eligible(row)) {
        return false;
      }
      InvoiceInboxApply.Corrected corrected = InvoiceInboxApply.applyCorrection(row,
          InvoiceInboxVendorAddressRefresh::refresh);
      return corrected.refusal() == null && corrected.changed();
    } catch (JSONException | RuntimeException e) {
      log.warn("Invoice inbox vendor address refresh failed: {}", e.getClass().getSimpleName());
      return false;
    }
  }

  private static boolean eligible(IncomingDocument row) {
    String status = row.getStatus();
    return InvoiceInboxStatusPolicy.PENDING_REVIEW.equals(status) || "READY".equals(status)
        || (InvoiceInboxStatusPolicy.ERROR.equals(status)
            && InvoiceInboxValidator.MISSING_FIELDS.equals(row.getErrorCode()));
  }
}
