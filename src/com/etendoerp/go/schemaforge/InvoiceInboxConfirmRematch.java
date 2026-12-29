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
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_NAME;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_PRODUCT;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ADDRESS_STATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_STATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_TAX_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_VENDOR;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.MATCHED_EXACT;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.MATCHED_HISTORY;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_LINKED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_NEW;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;

import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.ocr.InboxExistingRecords;
import com.etendoerp.go.schemaforge.ocr.OcrLookups;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Party;
import com.etendoerp.go.schemaforge.util.NeoDateFormat;

/**
 * ETP-6843 — what {@code confirm} asks AGAIN right before it creates anything: is the vendor, or a
 * product, that the stored document calls {@code new} still new? Two documents of the same new
 * supplier are read together, both store the vendor and the products as {@code new}, and the first
 * confirmation creates them; the second must link to those, never create a second copy.
 *
 * <p>Serialized: the vendor (client and tax id, else name) and then each product to create (client
 * and normalized name, in sorted order, so two confirmations always queue the same way) are locked
 * with a transaction advisory lock ({@link InvoiceInboxCreationLock}) and looked up AFTER the lock,
 * so a confirmation that waited sees what the one it waited for committed. Only exact rules count
 * ({@link InboxExistingRecords}): the tax id (or an exact name when the document has none) for the
 * vendor; the vendor's history of that printed text, else the exact normalized name, for a product.</p>
 *
 * <p>What a match does depends on who decided the {@code new}. A PRODUCT the person created on
 * purpose ({@code userCreated}, "Crear nuevo") is never looked at: it is created as asked. A product
 * only the matcher called new is a stale decision: one match is linked silently and the confirmation
 * goes on; several same-name products stop it (409 {@code product_exists}, the person chooses). A
 * VENDOR only the matcher called new is linked silently the same way; one the person created
 * ({@code userCreated}) that exists already stops the confirmation: the link is stored through the
 * review panel's own edit path ({@link InvoiceInboxApply#applyCorrection}) and the answer is 409
 * {@code vendor_exists}, so the person reviews the corrected document and confirms again. Several
 * vendors with the tax id are never guessed: they stop the confirmation too, naming the candidates.</p>
 */
final class InvoiceInboxConfirmRematch {

  private static final Logger log = LogManager.getLogger(InvoiceInboxConfirmRematch.class);
  private static final String KIND_VENDOR = "vendor";
  private static final String KIND_PRODUCT = "product";
  private static final String BY_TAX_ID = "taxId";
  private static final String BY_NAME = "name";
  private static final String KEY_UPDATED = "updated";
  private static final String KEY_CANDIDATES = "candidates";
  private static final String KEY_LINKED = "linked";

  private InvoiceInboxConfirmRematch() {
  }

  /** What the check decided: go on (possibly with links already stored) or answer a refusal. */
  static final class Outcome {
    static final Outcome NONE = new Outcome(null, false, 0);

    private final NeoResponse refusal;
    private final boolean vendorLinked;
    private final int productsLinked;

    private Outcome(NeoResponse refusal, boolean vendorLinked, int productsLinked) {
      this.refusal = refusal;
      this.vendorLinked = vendorLinked;
      this.productsLinked = productsLinked;
    }

    /** The refusal to answer, {@code null} when the confirmation goes on. */
    NeoResponse refusal() {
      return refusal;
    }

    /** Whether the new vendor was linked to an existing one (silently). */
    boolean vendorLinked() {
      return vendorLinked;
    }

    /** How many new products were linked to existing ones (silently). */
    int productsLinked() {
      return productsLinked;
    }

    /** Whether anything was linked, so the document the confirmation reads is another one. */
    boolean linkedAnything() {
      return vendorLinked || productsLinked > 0;
    }

    /** The {@code linkedAtConfirm} block of the confirm answer. */
    JSONObject toJson() throws JSONException {
      return new JSONObject().put(K_VENDOR, vendorLinked).put("products", productsLinked);
    }
  }

  /** A stale new product that already exists once ({@code link}) or several times. */
  private static final class ProductMatch {
    private final int position;
    private final Party link;
    private final String matchedBy;
    private final List<Party> several;

    private ProductMatch(int position, Party link, String matchedBy, List<Party> several) {
      this.position = position;
      this.link = link;
      this.matchedBy = matchedBy;
      this.several = several;
    }
  }

  /** What was found: the vendor and the products that exist already. */
  private static final class Plan {
    private Party vendor;
    private String vendorMatchedBy;
    private boolean vendorEdited;
    private List<Party> vendorSeveral = List.of();
    private final List<ProductMatch> products = new ArrayList<>();

    private boolean vendorBlocks() {
      return !vendorSeveral.isEmpty() || (vendor != null && vendorEdited);
    }

    private boolean blocks() {
      return vendorBlocks() || products.stream().anyMatch(match -> match.link == null);
    }

    private boolean hasLinks() {
      return vendor != null || products.stream().anyMatch(match -> match.link != null);
    }

    private int linkedProducts() {
      return (int) products.stream().filter(match -> match.link != null).count();
    }
  }

  /**
   * Asks again and acts as the class comment says. The locks it takes live until the end of the
   * transaction, that is until the confirmation commits or answers.
   *
   * @param row      the locked row
   * @param document the stored document
   * @param lookups  the lookups of the document type
   * @return what to do next
   * @throws JSONException when the corrected document or the answer cannot be built
   */
  static Outcome run(IncomingDocument row, JSONObject document, Optional<OcrLookups> lookups)
      throws JSONException {
    if (lookups.isEmpty()) {
      return Outcome.NONE;
    }
    JSONObject header = document.optJSONObject(K_HEADER);
    JSONObject vendor = header == null ? null : header.optJSONObject(K_VENDOR);
    JSONArray lines = document.optJSONArray(K_LINES);
    boolean newVendor = vendor != null && S_NEW.equals(vendor.optString(K_STATE, ""));
    List<Integer> newLines = InvoiceInboxProductRecheck.staleNewLines(lines);
    if (!newVendor && newLines.isEmpty()) {
      return Outcome.NONE;
    }
    OBContext.setAdminMode(true);
    try {
      Plan plan = plan(row, vendor, newVendor, lines, newLines, lookups.get());
      return plan.hasLinks() || plan.blocks() ? act(row, plan, lines, lookups.get())
          : Outcome.NONE;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  // ── Lock, then look ─────────────────────────────────────────────────────────────────────────

  private static Plan plan(IncomingDocument row, JSONObject vendor, boolean newVendor,
      JSONArray lines, List<Integer> newLines, OcrLookups lookups) throws JSONException {
    String clientId = row.getClient().getId();
    JSONObject extracted = vendor == null ? null : vendor.optJSONObject(K_EXTRACTED);
    String name = text(extracted, K_NAME);
    String taxId = text(extracted, K_TAX_ID);
    String vendorKey = newVendor ? InboxExistingRecords.vendorKey(name, taxId) : "";
    if (!vendorKey.isEmpty()) {
      InvoiceInboxCreationLock.take(KIND_VENDOR, clientId, vendorKey);
    }
    Plan plan = new Plan();
    String vendorId = vendor != null && S_LINKED.equals(vendor.optString(K_STATE, ""))
        ? vendor.optString(K_ID, null) : null;
    if (!vendorKey.isEmpty()) {
      vendorId = findVendor(plan, vendor, lookups, name, taxId, vendorId);
      if (plan.vendor != null) {
        // the vendor this confirmation is about to link to may lack an address that a confirmation of
        // another document creates: its lock goes before the product locks and before the row is written
        InvoiceInboxCreationLock.take(InvoiceInboxVendorAddressRefresh.LOCK_KIND, clientId,
            plan.vendor.id());
      }
    }
    lockProducts(clientId, lines, newLines);
    findProducts(plan, row, lines, newLines, lookups, vendorId);
    return plan;
  }

  /** The products to create, locked in the order of their keys; two confirmations queue the same way. */
  private static void lockProducts(String clientId, JSONArray lines, List<Integer> newLines) {
    TreeSet<String> keys = new TreeSet<>();
    for (int position : newLines) {
      String key = InboxExistingRecords.productKey(
          InvoiceInboxConfirmLines.productName(lines.optJSONObject(position)));
      if (!key.isEmpty()) {
        keys.add(key);
      }
    }
    for (String key : keys) {
      InvoiceInboxCreationLock.take(KIND_PRODUCT, clientId, key);
    }
  }

  /** Fills the vendor part of the plan; returns the vendor the lines are matched against. */
  private static String findVendor(Plan plan, JSONObject vendor, OcrLookups lookups, String name,
      String taxId, String current) {
    List<Party> found = InboxExistingRecords.vendors(lookups, name, taxId);
    if (found.size() == 1) {
      plan.vendor = found.get(0);
      plan.vendorMatchedBy = InboxExistingRecords.vendorKey(name, taxId).startsWith("tax:")
          ? BY_TAX_ID : BY_NAME;
      plan.vendorEdited = vendor.optBoolean(InvoiceInboxApplyResolution.USER_CREATED, false);
      return plan.vendor.id();
    }
    if (found.size() > 1) {
      plan.vendorSeveral = found;
    }
    return current;
  }

  private static void findProducts(Plan plan, IncomingDocument row, JSONArray lines,
      List<Integer> newLines, OcrLookups lookups, String vendorId) throws JSONException {
    Map<Integer, JSONObject> history = vendorId == null || newLines.isEmpty() ? Map.of()
        : InvoiceInboxProductRecheck.confident(lookups, vendorId, row.getExtractedData(), lines,
            newLines, Set.of(MATCHED_HISTORY));
    for (int position : newLines) {
      JSONObject booked = history.get(position);
      if (booked != null) {
        plan.products.add(new ProductMatch(position,
            new Party(booked.optString(K_ID), booked.optString(K_NAME)), MATCHED_HISTORY, null));
        continue;
      }
      List<Party> named = InboxExistingRecords.productsNamed(lookups,
          InvoiceInboxConfirmLines.productName(lines.optJSONObject(position)));
      if (named.size() == 1) {
        plan.products.add(new ProductMatch(position, named.get(0), MATCHED_EXACT, null));
      } else if (named.size() > 1) {
        plan.products.add(new ProductMatch(position, null, null, named));
      }
    }
  }

  private static String text(JSONObject object, String key) {
    return object == null ? "" : object.optString(key, "").trim();
  }

  // ── Act ─────────────────────────────────────────────────────────────────────────────────────

  private static Outcome act(IncomingDocument row, Plan plan, JSONArray lines,
      OcrLookups lookups) throws JSONException {
    if (plan.hasLinks()) {
      NeoResponse stored;
      try {
        stored = InvoiceInboxApply.applyCorrection(row, edit -> link(edit, plan)).refusal();
      } catch (InvoiceInboxApply.Refusal refusal) {
        return new Outcome(refusal.response(), false, 0);
      }
      if (stored != null) {
        return new Outcome(stored, false, 0);
      }
    }
    if (plan.blocks()) {
      log.info("Inbox confirm {}: the vendor or a product of the document already exists; "
          + "the confirmation stops for the review", row.getId());
      return new Outcome(refusal(row, plan, lines, lookups), false, 0);
    }
    log.info("Inbox confirm {}: linked to what already exists (vendor: {}, products: {})",
        row.getId(), plan.vendor != null, plan.linkedProducts());
    return new Outcome(null, plan.vendor != null, plan.linkedProducts());
  }

  /** The links, stored the way the panel stores a person's choice (same operations, same recompute). */
  private static void link(InvoiceInboxApply.Edit edit, Plan plan) throws JSONException {
    if (plan.vendor != null) {
      InvoiceInboxApply.editVendor(edit, new JSONObject()
          .put("op", InvoiceInboxApply.OP_SELECT_VENDOR).put(K_ID, plan.vendor.id()));
      // the matcher's own reading, not a pick of the person (selectVendor stamps "manual")
      edit.vendor().put(K_MATCHED_BY, plan.vendorMatchedBy);
    }
    for (ProductMatch match : plan.products) {
      if (match.link == null) {
        continue;
      }
      JSONObject line = edit.lines().getJSONObject(match.position);
      InvoiceInboxApplyResolution.selectProduct(edit, new JSONObject()
          .put("op", InvoiceInboxApply.OP_SELECT_PRODUCT).put(K_INDEX, line.getInt(K_INDEX))
          .put(K_ID, match.link.id()));
      line.getJSONObject(K_PRODUCT).put(K_MATCHED_BY, match.matchedBy);
    }
  }

  /** 409: the document is not what the person confirmed; reload it, review it, confirm again. */
  private static NeoResponse refusal(IncomingDocument row, Plan plan, JSONArray lines,
      OcrLookups lookups) throws JSONException {
    boolean vendorSide = plan.vendorBlocks();
    JSONObject details = new JSONObject()
        .put(KEY_UPDATED, NeoDateFormat.toAuditToken(row.getUpdated()))
        .put(InvoiceInboxEditGate.KEY_DOCUMENT_STATUS, row.getStatus())
        .put("products", productsJson(plan, lines));
    if (plan.vendor != null || !plan.vendorSeveral.isEmpty()) {
      details.put(K_VENDOR, vendorJson(plan, lookups));
    }
    return InvoiceInboxEditGate.refuse(409,
        vendorSide ? InvoiceInboxConfirm.CODE_VENDOR_EXISTS
            : InvoiceInboxConfirm.CODE_PRODUCT_EXISTS,
        vendorSide ? InvoiceInboxMessages.VENDOR_EXISTS : InvoiceInboxMessages.PRODUCT_EXISTS,
        details);
  }

  private static JSONObject vendorJson(Plan plan, OcrLookups lookups) throws JSONException {
    JSONObject json = new JSONObject().put(KEY_LINKED, plan.vendor != null);
    if (plan.vendor != null) {
      // ETP-6843 CP-01: whether the linked vendor has an address NOW (PRESENT, MISSING or UNKNOWN when
      // it could not be read), so the panel tells the person what is left to do instead of asking the
      // same confirmation again
      String addressState = InvoiceInboxVendorAddressRefresh.live(plan.vendor.id(),
          Optional.of(lookups)).state().name();
      return json.put(K_ID, plan.vendor.id()).put(K_NAME, plan.vendor.name())
          .put(K_ADDRESS_STATE, addressState);
    }
    return json.put(KEY_CANDIDATES, partiesJson(plan.vendorSeveral));
  }

  private static JSONArray productsJson(Plan plan, JSONArray lines) throws JSONException {
    JSONArray out = new JSONArray();
    for (ProductMatch match : plan.products) {
      JSONObject json = new JSONObject()
          .put(K_INDEX, lines.optJSONObject(match.position).optInt(K_INDEX, match.position))
          .put(KEY_LINKED, match.link != null);
      if (match.link != null) {
        json.put(K_ID, match.link.id()).put(K_NAME, match.link.name());
      } else {
        json.put(KEY_CANDIDATES, partiesJson(match.several));
      }
      out.put(json);
    }
    return out;
  }

  private static JSONArray partiesJson(List<Party> parties) throws JSONException {
    JSONArray out = new JSONArray();
    for (Party party : parties) {
      out.put(new JSONObject().put(K_ID, party.id()).put(K_NAME, party.name()));
    }
    return out;
  }
}
