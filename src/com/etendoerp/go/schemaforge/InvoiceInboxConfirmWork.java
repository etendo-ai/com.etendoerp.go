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

import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_DOCUMENT_NO;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_EXTRACTED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_HEADER;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_INVOICE_DATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_LINES;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_PRODUCT;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_STATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_TAX;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_TAX_RATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_VENDOR;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_LINKED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_NEW;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.openbravo.base.model.Property;
import org.openbravo.model.common.invoice.InvoiceLine;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.weld.WeldUtils;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.erpCommon.utility.Utility;
import org.openbravo.model.common.businesspartner.BusinessPartner;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.model.financialmgmt.payment.FIN_PaymentMethod;
import org.openbravo.model.financialmgmt.payment.PaymentTerm;
import org.openbravo.service.db.DalConnectionProvider;

import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.handlers.ContactTypeRules;
import com.etendoerp.go.schemaforge.ocr.InboxDocument;
import com.etendoerp.go.schemaforge.ocr.InboxTaxIdKey;
import com.etendoerp.go.schemaforge.ocr.InvoiceInboxTotals;
import com.etendoerp.go.schemaforge.ocr.OcrLookups;

/**
 * Creates, for ONE inbox document, everything its confirmation needs and completes the invoice
 * (ETP-6051), as one unit of work with one commit: the completion.
 *
 * <p>Everything is written flush-only BEFORE the completion, in this order: the vendor and its
 * address when the vendor is new, the products when a line's product is new, the invoice header and
 * its lines (all through the NEO create pipeline, {@link BatchService#executeInCallerTransaction},
 * so defaults, callouts, cascades and customizations are the ones of the SPA's own batch), the
 * original file attached to the invoice as its main document, and the inbox row linked
 * ({@code C_INVOICE_ID}, {@code STATUS = CONFIRMED}, error cleared). Then
 * {@link InvoiceCompletionService#completeInvoiceOrThrow}, which commits all of it on success and
 * rolls all of it back on a refusal: no half-created invoice, vendor or product. After the
 * completion nothing may be written in the unit; the answer is read by id.</p>
 *
 * <p>Any failure is a {@link Stop}: the caller rolls back and records the failure in a new
 * transaction. Collaborators: {@link InvoiceInboxConfirmSeeds} (vendor), {@link
 * InvoiceInboxConfirmLines} (lines, products), {@link InvoiceInboxConfirmAttachment} (the file).</p>
 */
final class InvoiceInboxConfirmWork {

  private static final Logger log = LogManager.getLogger(InvoiceInboxConfirmWork.class);
  private static final String SPEC_CONTACTS = "contacts";
  private static final String SPEC_PRODUCT = "product";
  private static final String SPEC_INVOICE = "purchase-invoice";
  private static final String KEY_FAILED_AT = "failedAt";
  private static final String KEY_DETAIL = "detail";
  /** The kind of the creation lock of the address of an existing vendor (ETP-6843). */
  private static final String KIND_VENDOR_ADDRESS = InvoiceInboxVendorAddressRefresh.LOCK_KIND;
  private static final String OP_VENDOR = "bp";
  private static final String OP_ADDRESS = "loc";
  private static final String OP_INVOICE = "inv";
  private static final String OP_PRODUCT = "p";
  private static final String OP_LINE = "ln";
  static final String OP_TERM = "term";
  private static final String K_BUSINESS_PARTNER = "businessPartner";
  private static final String K_ERROR = "error";
  private static final String K_MESSAGE = "message";
  private static final String K_MESSAGE_KEYS = "messageKeys";

  /**
   * A failure of the unit: a reason to record (an identifier with its parameters, plus its English
   * text as the message, for the logs and the live answer), or a refusal to answer as it is.
   */
  static final class Stop extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final transient NeoResponse refusal;
    private final transient InvoiceInboxFailureDetail.Detail detail;

    Stop(InvoiceInboxFailureDetail.Detail detail) {
      super(detail.text());
      this.refusal = null;
      this.detail = detail;
    }

    Stop(NeoResponse refusal) {
      super("refused");
      this.refusal = refusal;
      this.detail = null;
    }

    /** Returns the reason to record, {@code null} when the failure is a refusal. */
    InvoiceInboxFailureDetail.Detail detail() {
      return detail;
    }

    /** Returns the refusal to answer as it is, {@code null} when the failure is to be recorded. */
    NeoResponse refusal() {
      return refusal;
    }
  }

  /** What a confirmed document produced. */
  static final class Done {
    final String invoiceId;
    final boolean adjusted;
    final boolean createdVendor;
    final int createdProducts;
    final boolean totalMismatch;
    /**
     * ETP-6520: what the purchase auto-matching left on each line of the committed invoice, read
     * from the persisted rows ({@link PurchaseInvoiceMatchingReport}); {@code null} when the
     * producer did not read it, in which case {@link #matchingOrRead()} reads it.
     */
    final JSONArray matching;
    /** The vendor this unit created, {@code null} when it created none (ETP-6843). */
    final String vendorId;
    /**
     * ETP-6843: what the confirmation linked to records another document created meanwhile
     * ({@code {vendor, products}}), {@code null} when it linked nothing.
     */
    JSONObject linkedAtConfirm;
    /** ETP-6843 CP-01: the confirmation created the address of the EXISTING vendor it linked. */
    boolean createdVendorAddress;

    Done(String invoiceId, boolean adjusted, boolean createdVendor, int createdProducts,
        boolean totalMismatch) {
      this(invoiceId, adjusted, createdVendor, createdProducts, totalMismatch, null, null);
    }

    Done(String invoiceId, boolean adjusted, boolean createdVendor, int createdProducts,
        boolean totalMismatch, JSONArray matching) {
      this(invoiceId, adjusted, createdVendor, createdProducts, totalMismatch, matching, null);
    }

    Done(String invoiceId, boolean adjusted, boolean createdVendor, int createdProducts,
        boolean totalMismatch, JSONArray matching, String vendorId) {
      this.vendorId = vendorId;
      this.totalMismatch = totalMismatch;
      this.invoiceId = invoiceId;
      this.adjusted = adjusted;
      this.createdVendor = createdVendor;
      this.createdProducts = createdProducts;
      this.matching = matching;
    }

    /** Records what the confirmation linked to existing records (ETP-6843); returns this. */
    Done withLinked(JSONObject linked) {
      this.linkedAtConfirm = linked;
      return this;
    }

    /** The per-line matching of the invoice: the one this unit read, else read now; never null. */
    JSONArray matchingOrRead() {
      return matching != null ? matching : PurchaseInvoiceMatchingReport.forInvoiceOrEmpty(invoiceId);
    }
  }

  private final IncomingDocument row;
  private final String rowId;
  private final JSONObject header;
  private PaymentTerm paymentTerm;
  private FIN_PaymentMethod paymentMethod;
  private final JSONObject vendor;
  private final JSONArray lines;
  private final OcrLookups lookups;
  private final Map<Integer, String> productIds = new HashMap<>();
  private String vendorId;
  private String locationId;
  private boolean createdVendor;
  private boolean createdAddress;

  private InvoiceInboxConfirmWork(IncomingDocument row, JSONObject document, OcrLookups lookups) {
    this.row = row;
    this.rowId = row.getId();
    this.header = document.optJSONObject(K_HEADER);
    this.vendor = header.optJSONObject(K_VENDOR);
    this.lines = document.optJSONArray(K_LINES);
    this.lookups = lookups;
  }

  /**
   * Runs the unit. Always in admin mode (as the creation precedents), with the batch scope of the
   * request opened here and closed after the commit; the checks of the user (organization, window,
   * the role's access to each spec) were made before and by the pipeline.
   *
   * @param row      the locked row
   * @param document the stored document
   * @param lookups  the lookups of the document type
   * @return what was produced
   * @throws Stop when the unit failed
   */
  static Done run(IncomingDocument row, JSONObject document, Optional<OcrLookups> lookups) {
    if (lookups.isEmpty()) {
      throw new Stop(InvoiceInboxFailureDetail.of(InvoiceInboxFailureDetail.NO_LOOKUPS));
    }
    InvoiceInboxConfirmWork work = new InvoiceInboxConfirmWork(row, document, lookups.get());
    OBContext.setAdminMode(true);
    NeoBatchScope previous = NeoBatchScope.open(false, false);
    try {
      work.paymentTerm = InvoiceInboxPaymentTerms.resolveForConfirmation(work.header, row);
      work.paymentMethod = InvoiceInboxPaymentMethods.resolveForConfirmation(work.header, row);
      work.createMasterData();
      String invoiceId = work.createInvoice();
      boolean adjusted = Boolean.TRUE.equals(row.isAdjusted());
      boolean mismatch = work.totalMismatch(document);
      work.completeInvoice(invoiceId);
      // From here the unit is committed: nothing below may fail the confirmation.
      afterCommit();
      // Read-only, and never failing: it is information about a document already committed.
      JSONArray matching = PurchaseInvoiceMatchingReport.forInvoiceOrEmpty(invoiceId);
      Done done = new Done(invoiceId, adjusted, work.createdVendor, work.productIds.size(),
          mismatch, matching, work.createdVendor ? work.vendorId : null);
      done.createdVendorAddress = work.createdAddress;
      return done;
    } catch (JSONException | IOException e) {
      log.warn("Inbox confirm: the unit failed: {}", e.getMessage());
      throw new Stop(InvoiceInboxFailureDetail.of(InvoiceInboxFailureDetail.COMPLETION_ERROR));
    } finally {
      NeoBatchScope.close(previous);
      OBContext.restorePreviousMode();
    }
  }

  /** The warning of the document, read from the stored document before anything is written. */
  private boolean totalMismatch(JSONObject document) {
    return InvoiceInboxSummary.totalMismatch(document,
        InvoiceInboxLiveChecks.documentCurrency(document, row));
  }

  /** The actions queued for after the commit; a failure of one is logged, never raised. */
  private static void afterCommit() {
    try {
      NeoBatchScope.runAfterCommitActions();
    } catch (RuntimeException e) {
      log.warn("Inbox confirm: an after-commit action failed: {}", e.getMessage());
    }
  }

  // ── Vendor and products ─────────────────────────────────────────────────────────────────────

  private void createMasterData() throws JSONException {
    JSONArray ops = new JSONArray();
    planVendor(ops);
    planProducts(ops);
    Map<String, String> created = ops.length() == 0 ? Map.of() : runOps(ops);
    if (createdVendor) {
      vendorId = created.get(OP_VENDOR);
      locationId = created.get(OP_ADDRESS);
      BusinessPartner supplier = OBDal.getInstance().get(BusinessPartner.class, vendorId);
      supplier.setPOPaymentTerms(paymentTerm);
      if (InvoiceInboxPaymentMethods.savesOnNewVendor(header)) {
        // The method the document printed (or the user chose) is the new vendor's card (ETP-6890);
        // an existing vendor's card is never touched, and a default is not stored as the vendor's.
        supplier.setPOPaymentMethod(paymentMethod);
      }
      OBDal.getInstance().save(supplier);
    } else if (createdAddress) {
      locationId = created.get(OP_ADDRESS);
    }
    for (int i = 0; i < lines.length(); i++) {
      String id = created.get(OP_PRODUCT + i);
      if (id != null) {
        productIds.put(i, id);
      }
    }
  }

  private void planVendor(JSONArray ops) throws JSONException {
    if (S_LINKED.equals(vendor.optString(K_STATE, ""))) {
      vendorId = vendor.optString(K_ID);
      // Admin mode sees every client: the vendor must be this tenant's (or System's) own.
      if (TenantOwnership.loadOwnedByClient(BusinessPartner.class, vendorId) == null) {
        throw new Stop(InvoiceInboxConfirmChecks.vendorAddressMissing());
      }
      locationId = lookups.vendorAddress(vendorId).locationId();
      if (StringUtils.isBlank(locationId)) {
        planLinkedAddress(ops);
      }
      return;
    }
    JSONObject extracted = vendor.optJSONObject(K_EXTRACTED);
    List<InvoiceInboxConfirmSeeds.CountryRow> countries = InvoiceInboxLiveChecks.countries();
    if (!S_NEW.equals(vendor.optString(K_STATE, ""))) {
      throw new Stop(InvoiceInboxConfirmChecks.vendorAddressMissing());
    }
    String countryId = usableCountryId(extracted, countries);
    boolean categoryType = ContactTypeRules.isEnabled();
    String category = InvoiceInboxConfirmLookups.purchaseContactCategory(
        row.getClient().getId());
    if (category == null && categoryType) {
      // The popup stops here too: never a customer-only contact by accident.
      throw new Stop(InvoiceInboxFailureDetail.of(InvoiceInboxFailureDetail.NO_VENDOR_CATEGORY));
    }
    ops.put(op(OP_VENDOR, SPEC_CONTACTS, K_BUSINESS_PARTNER, null, withOrganization(
        withTaxIdKey(InvoiceInboxConfirmSeeds.vendorBody(extracted, categoryType, category),
            extracted))));
    ops.put(op(OP_ADDRESS, SPEC_CONTACTS, "locationAddress", OP_VENDOR,
        InvoiceInboxConfirmSeeds.addressBody(extracted, countryId,
            checkedRegion(extracted, countryId))
            .put(K_BUSINESS_PARTNER, BatchService.REF_PREFIX + OP_VENDOR)));
    createdVendor = true;
  }

  /**
   * A vendor block stored before the tax id key existed has none: the key is the suggestion of its
   * country and tax id, so the handler never validates a foreign tax id as a Spanish NIF (ETP-6843).
   */
  private JSONObject withTaxIdKey(JSONObject body, JSONObject extracted) throws JSONException {
    if (!body.has(InvoiceInboxConfirmSeeds.KEY_TAX_ID_KEY)) {
      body.put(InvoiceInboxConfirmSeeds.KEY_TAX_ID_KEY, InboxTaxIdKey.effective(lookups, extracted));
    }
    return body;
  }

  /**
   * The country of the address to create, after the gap rule of a new vendor's address: the same rule
   * the review told (ETP-6361), an identifier with the fields, never the raw
   * "Missing required field(s): streetName" of the address handler. Used for a new vendor and for the
   * address of a linked vendor without any location (ETP-6843).
   */
  private static String usableCountryId(JSONObject extracted,
      List<InvoiceInboxConfirmSeeds.CountryRow> countries) {
    String countryId = InvoiceInboxConfirmSeeds.countryId(
        InvoiceInboxConfirmSeeds.printedCountry(extracted), countries);
    InvoiceInboxAddressGap gap = InvoiceInboxAddressGap.of(extracted,
        InvoiceInboxApplyVendorAddress.structuredEnabled(), () -> countries);
    if (gap != null) {
      // flag off: the refusal as before the flag; flag on: the identifier with the fields
      if (gap.structured()) {
        throw new Stop(gap.failure());
      }
      throw new Stop(InvoiceInboxConfirmChecks.vendorAddressMissing());
    }
    if (countryId == null) {
      throw new Stop(InvoiceInboxConfirmChecks.vendorAddressMissing());
    }
    return countryId;
  }

  /**
   * ETP-6843 CP-01: a linked vendor without a bill-to address. With active locations none of which is a
   * bill-to one, the confirmation stops (nothing is marked or created); with none at all and the draft
   * of the document's address (the one the person reviewed), the location is created for the EXISTING
   * vendor in this same unit, with the pipeline of a new vendor's address, and becomes the invoice's
   * bill-to. Serialized per vendor and asked again under the lock, so two confirmations of the same
   * vendor create one address: the second finds the first one's.
   */
  private void planLinkedAddress(JSONArray ops) throws JSONException {
    if (lookups.vendorHasActiveLocation(vendorId)) {
      throw new Stop(InvoiceInboxConfirmChecks.vendorAddressNotBillTo());
    }
    JSONObject draft = vendor.optJSONObject(InboxDocument.K_ADDRESS_DRAFT);
    if (draft == null) {
      throw new Stop(InvoiceInboxConfirmChecks.vendorAddressMissing());
    }
    if (!InvoiceInboxVendorAddressRefresh.vendorWritable(vendorId)) {
      throw new Stop(InvoiceInboxConfirmChecks.vendorAddressMissing());
    }
    InvoiceInboxCreationLock.take(KIND_VENDOR_ADDRESS, row.getClient().getId(), vendorId);
    OcrLookups.Address again = lookups.vendorAddress(vendorId);
    if (StringUtils.isNotBlank(again.locationId())) {
      locationId = again.locationId();
      return;
    }
    if (lookups.vendorHasActiveLocation(vendorId)) {
      throw new Stop(InvoiceInboxConfirmChecks.vendorAddressNotBillTo());
    }
    List<InvoiceInboxConfirmSeeds.CountryRow> countries = InvoiceInboxLiveChecks.countries();
    String countryId = usableCountryId(draft, countries);
    ops.put(op(OP_ADDRESS, SPEC_CONTACTS, "locationAddress", null,
        InvoiceInboxConfirmSeeds.addressBody(draft, countryId, checkedRegion(draft, countryId))
            .put(K_BUSINESS_PARTNER, vendorId).put("parentId", vendorId)));
    createdAddress = true;
  }

  /**
   * The region of the address to create (ETP-6361): the stored one only while it still exists, is
   * usable and belongs to the address' country; a stale or foreign one is left out rather than
   * failing the confirm or storing an inconsistent address.
   */
  private String checkedRegion(JSONObject extracted, String countryId) {
    String regionId = extracted == null ? "" : extracted.optString(InvoiceInboxConfirmSeeds.K_REGION,
        "");
    if (StringUtils.isBlank(regionId)) {
      return null;
    }
    return lookups.regionById(regionId).filter(region -> countryId.equals(region.countryId()))
        .map(OcrLookups.RegionRef::id).orElse(null);
  }

  private void planProducts(JSONArray ops) throws JSONException {
    for (int i = 0; i < lines.length(); i++) {
      JSONObject line = lines.getJSONObject(i);
      JSONObject product = line.optJSONObject(K_PRODUCT);
      if (product != null && S_NEW.equals(product.optString(K_STATE, ""))) {
        String taxCategory = InvoiceInboxConfirmLookups.taxCategoryOf(taxIdOf(line));
        ops.put(op(OP_PRODUCT + i, SPEC_PRODUCT, SPEC_PRODUCT, null,
            withOrganization(InvoiceInboxConfirmLines.productBody(line, taxCategory,
                nextProductKey()))));
      }
    }
  }

  /**
   * Pins the organization of the row on a body: in admin mode the pipeline would take the CURRENT
   * organization of the user's context, which may differ from the one the document belongs to (and
   * which the currency and rate checks use).
   */
  private JSONObject withOrganization(JSONObject body) throws JSONException {
    return body.put("organization", row.getOrganization().getId());
  }

  /**
   * The next number of the document sequence of the products, consumed in this transaction. */
  private String nextProductKey() {
    String key = Utility.getDocumentNoConnection(OBDal.getInstance().getConnection(false),
        new DalConnectionProvider(false), row.getClient().getId(), "M_Product", true);
    if (StringUtils.isBlank(key)) {
      throw new Stop(InvoiceInboxFailureDetail.of(InvoiceInboxFailureDetail.NO_PRODUCT_SEQUENCE));
    }
    return key;
  }

  // ── The invoice ─────────────────────────────────────────────────────────────────────────────

  private String createInvoice() throws JSONException {
    JSONArray ops = new JSONArray();
    ops.put(op(OP_INVOICE, SPEC_INVOICE, "Header", null, withOrganization(headerBody())));
    for (int i = 0; i < lines.length(); i++) {
      JSONObject line = lines.getJSONObject(i);
      JSONObject body = InvoiceInboxConfirmLines.lineBody(line, productIdOf(i, line),
          resolvedTax(line));
      ops.put(op(OP_LINE + i, SPEC_INVOICE, "Lines", OP_INVOICE, body));
    }
    Map<String, String> created = runOps(ops);
    JSONArray extraction = InvoiceInboxSourceText.originalLines(row.getExtractedData());
    if (extraction != null && extraction.length() > 0) {
      PurchaseInvoiceProductHistory.memoryColumn()
          .ifPresent(column -> saveOcrMemory(column, created, extraction));
    }
    return created.get(OP_INVOICE);
  }

  private void saveOcrMemory(Property column, Map<String, String> created, JSONArray extraction) {
    for (int i = 0; i < lines.length(); i++) {
      String value = InvoiceInboxSourceText.forLine(extraction, lines.optJSONObject(i),
          column.getFieldLength());
      if (value == null) {
        continue;
      }
      String lineId = created.get(OP_LINE + i);
      InvoiceLine invoiceLine = lineId == null ? null
          : OBDal.getInstance().get(InvoiceLine.class, lineId);
      if (invoiceLine == null) {
        throw new Stop(InvoiceInboxFailureDetail.of(InvoiceInboxFailureDetail.COMPLETION_ERROR));
      }
      invoiceLine.set(column.getName(), value);
    }
  }

  private JSONObject headerBody() throws JSONException {
    JSONObject body = new JSONObject().put(K_BUSINESS_PARTNER, vendorId)
        .put("partnerAddress", locationId).put("paymentTerms", paymentTerm.getId())
        .put("paymentMethod", paymentMethod.getId());
    String documentNo = header.optString(K_DOCUMENT_NO, "").trim();
    if (!documentNo.isEmpty()) {
      body.put("orderReference", documentNo);
    }
    body.put("invoiceDate", header.optString(K_INVOICE_DATE, ""));
    String currencyId = InvoiceInboxLiveChecks.documentCurrencyId(header, row,
        row.getOrganization().getId());
    if (currencyId != null) {
      body.put("currency", currencyId);
    }
    return body;
  }

  private String productIdOf(int position, JSONObject line) throws JSONException {
    String created = productIds.get(position);
    return created != null ? created : line.getJSONObject(K_PRODUCT).optString(K_ID);
  }

  /** The tax id of the line: the stored one, else the tax the vendor's address determines now. */
  private String resolvedTax(JSONObject line) throws JSONException {
    String stored = taxIdOf(line);
    if (stored != null || line.isNull(K_TAX_RATE) || !line.has(K_TAX_RATE)) {
      return stored;
    }
    OcrLookups.TaxAnswer answer = lookups.defaultTax(locationId,
        header.optString(K_INVOICE_DATE, null), new BigDecimal(line.get(K_TAX_RATE).toString()));
    return answer.chosen() == null ? null : answer.chosen().id();
  }

  private static String taxIdOf(JSONObject line) {
    JSONObject tax = line.optJSONObject(K_TAX);
    String id = tax == null ? "" : tax.optString(K_ID, "");
    return id.isEmpty() ? null : id;
  }

  // ── Before and through the completion ───────────────────────────────────────────────────────

  private void completeInvoice(String invoiceId) throws JSONException, IOException {
    OBDal.getInstance().flush();
    Invoice invoice = OBDal.getInstance().get(Invoice.class, invoiceId);
    OBDal.getInstance().getSession().refresh(invoice);
    invoice.setPaymentTerms(paymentTerm);
    invoice.setPaymentMethod(paymentMethod);
    String paymentNote = InvoiceInboxPaymentTerms.mixedScheduleNote(header);
    if (!paymentNote.isEmpty()) {
      String prior = StringUtils.defaultString(invoice.getDescription());
      String note = StringUtils.abbreviate(paymentNote, 255);
      int available = 254 - note.length();
      String head = prior.isBlank() || available < 4 ? ""
          : StringUtils.abbreviate(prior, available) + "\n";
      invoice.setDescription(head + note);
    }
    OBDal.getInstance().save(invoice);
    applyGlobalDiscount(invoice);
    InvoiceInboxConfirmVerify.verify(invoice, header, lines);
    InvoiceInboxConfirmAttachment.attach(rowId, invoiceId);
    link(invoice);
    NeoQuotaCreateCheck.requireAllowedDocument(invoice);
    DocumentCurrencyRate.requireRateForCompletion(invoice, Invoice.PROPERTY_ETGOCURRENCYRATE);
    InvoiceSifPreset.applyBeforeCompletion(invoice, null);
    complete(invoiceId);
  }

  /**
   * The document-level discount (ETP-6361), as completing a purchase invoice with a total discount
   * does: the percent goes to {@code etgoTotalDiscount} and {@link TotalDiscountService#recalculate}
   * creates the negative discount line of each tax group (HALF_UP per group). Done before the
   * verification, so the totals the engine now holds are the ones the model computes with the same
   * discount. A document without a usable discount does nothing; the service never throws (it logs),
   * so a failure to create the lines shows up as a totals divergence in the verification.
   */
  private void applyGlobalDiscount(Invoice invoice) {
    BigDecimal percent = InvoiceInboxTotals.headerDiscount(header);
    if (percent == null || percent.signum() <= 0 || !InvoiceInboxTotals.isValidGlobalDiscount(percent)) {
      return;
    }
    invoice.setEtgoTotalDiscount(percent);
    OBDal.getInstance().save(invoice);
    OBDal.getInstance().flush();
    WeldUtils.getInstanceFromStaticBeanManager(TotalDiscountService.class)
        .recalculate(invoice.getId(), true);
    OBDal.getInstance().flush();
    OBDal.getInstance().getSession().refresh(invoice);
  }

  /** The completion: its business refusals are translated and safe to show; infrastructure ones are not. */
  private static void complete(String invoiceId) {
    try {
      InvoiceCompletionService.completeInvoiceOrThrow(invoiceId, OBContext.getOBContext());
    } catch (OBException e) {
      // The message is built by the completion (already translated): it cannot be an identifier.
      // Its message keys (a closed period names PeriodNotAvailable) travel as the stable identity.
      List<String> keys = e instanceof InvoiceCompletionService.CompletionRefusal
          ? ((InvoiceCompletionService.CompletionRefusal) e).messageKeys() : List.of();
      throw new Stop(InvoiceInboxFailureDetail.ofRefusal(e.getMessage(), keys));
    } catch (IllegalStateException e) {
      log.warn("Inbox confirm: the completion failed: {}", e.getMessage());
      throw new Stop(InvoiceInboxFailureDetail.of(InvoiceInboxFailureDetail.COMPLETION_ERROR));
    }
  }

  /**
   * The row now points at its invoice and is CONFIRMED; rolled back with everything on a failure.
   * Its list total becomes the invoice's grand total (the document's printed total can differ from
   * what was created); nothing rewrites the column afterwards: {@code syncFrom} only runs for rows
   * still being processed or edited. {@code TOTAL_MISMATCH} is left as it was (it records that the
   * document diverged, and nothing reads it for a confirmed row).
   *
   * <p>The supplier of the invoice (the matched one or the one created by this confirmation) is
   * persisted on the row too: {@code syncFrom} only sets {@code C_BPARTNER_ID} for a {@code linked}
   * vendor, so a vendor created at confirm time left it empty and the list's supplier filter
   * ({@code businessPartner equals <id>}) lost every confirmed row of that supplier.</p>
   */
  private void link(Invoice invoice) throws JSONException {
    row.setInvoice(invoice);
    BusinessPartner supplier = invoice.getBusinessPartner();
    if (supplier != null) {
      row.setBusinessPartner(supplier);
    }
    JSONObject stored = new JSONObject(row.getCurrentData());
    JSONObject storedHeader = stored.getJSONObject(K_HEADER);
    for (String field : new String[] { InvoiceInboxPaymentTerms.PAYMENT_TERMS,
        InvoiceInboxPaymentTerms.PROPOSED, InvoiceInboxPaymentTerms.DUE,
        InvoiceInboxPaymentTerms.PRINTED_DUE, InvoiceInboxPaymentTerms.MIXED,
        InvoiceInboxPaymentTerms.PRINTED_TERMS, InvoiceInboxPaymentTerms.ORIGINAL,
        InvoiceInboxPaymentTerms.NOTICE, InvoiceInboxPaymentTerms.REQUESTED_DUE,
        InvoiceInboxPaymentTerms.SHIFTED }) {
      storedHeader.put(field, header.opt(field));
    }
    row.setCurrentData(stored.toString());
    if (invoice.getGrandTotalAmount() != null) {
      row.setGrandTotalAmount(invoice.getGrandTotalAmount());
    }
    row.setStatus(InvoiceInboxConfirmClaim.STATUS_CONFIRMED);
    row.setErrorCode(null);
    row.setErrorDetail(null);
    OBDal.getInstance().save(row);
    OBDal.getInstance().flush();
  }

  // ── The pipeline ────────────────────────────────────────────────────────────────────────────

  static JSONObject op(String id, String spec, String entity, String parentRef,
      JSONObject body) throws JSONException {
    JSONObject op = new JSONObject().put("id", id).put("spec", spec).put("entity", entity)
        .put("body", body);
    if (parentRef != null) {
      op.put("parentRef", parentRef);
    }
    return op;
  }

  /** Runs the operations in the caller's transaction; the ids they created by operation id. */
  static Map<String, String> runOps(JSONArray ops) throws JSONException {
    JSONObject result = BatchService.forBatchOnly().executeInCallerTransaction(ops);
    if (result.has(KEY_FAILED_AT)) {
      Map<String, Object> step = stepParams(result, ops);
      String stepText = InvoiceInboxFailureDetail.stepText(step);
      log.warn("Inbox confirm: the creation failed at {}: {}", stepText, result);
      JSONArray persisted = result.optJSONArray("persisted");
      if (persisted != null && persisted.length() > 0 || !result.optBoolean("atomic", true)) {
        log.warn("Inbox confirm: records survived the rollback at {}: {}", stepText, persisted);
      }
      throw new Stop(stepFailure(step, result));
    }
    Map<String, String> ids = new HashMap<>();
    JSONArray done = result.optJSONArray("operations");
    for (int i = 0; done != null && i < done.length(); i++) {
      JSONObject item = done.getJSONObject(i);
      ids.put(item.optString("id"), item.optString("recordId"));
    }
    return ids;
  }

  /**
   * The step that failed as parameters: {@code step} (vendor, vendorAddress, header, line, product,
   * creation) plus {@code n} for a line (1-based) and {@code name} for a new product.
   */
  static Map<String, Object> stepParams(JSONObject failure, JSONArray ops) {
    JSONObject failedAt = failure.optJSONObject(KEY_FAILED_AT);
    String id = failedAt == null ? "" : failedAt.optString("id", "");
    Map<String, Object> step = new java.util.LinkedHashMap<>();
    if (OP_VENDOR.equals(id)) {
      step.put(InvoiceInboxFailureDetail.P_STEP, InvoiceInboxFailureDetail.STEP_VENDOR);
    } else if (OP_ADDRESS.equals(id)) {
      step.put(InvoiceInboxFailureDetail.P_STEP, InvoiceInboxFailureDetail.STEP_VENDOR_ADDRESS);
    } else if (OP_TERM.equals(id)) {
      step.put(InvoiceInboxFailureDetail.P_STEP, InvoiceInboxFailureDetail.STEP_PAYMENT_TERM);
    } else if (OP_INVOICE.equals(id)) {
      step.put(InvoiceInboxFailureDetail.P_STEP, InvoiceInboxFailureDetail.STEP_HEADER);
    } else if (id.startsWith(OP_LINE) && id.length() > OP_LINE.length()) {
      step.put(InvoiceInboxFailureDetail.P_STEP, InvoiceInboxFailureDetail.STEP_LINE);
      step.put(InvoiceInboxFailureDetail.P_N,
          Integer.parseInt(id.substring(OP_LINE.length())) + 1);
    } else if (id.startsWith(OP_PRODUCT) && id.length() > OP_PRODUCT.length()) {
      step.put(InvoiceInboxFailureDetail.P_STEP, InvoiceInboxFailureDetail.STEP_PRODUCT);
      step.put(InvoiceInboxFailureDetail.P_NAME, productName(ops, id));
    } else {
      step.put(InvoiceInboxFailureDetail.P_STEP, InvoiceInboxFailureDetail.STEP_CREATION);
    }
    return step;
  }

  /** The reason of a failed step: a duplicated search key has its own code, any other is raw. */
  private static InvoiceInboxFailureDetail.Detail stepFailure(Map<String, Object> step,
      JSONObject result) {
    String reason = reasonOf(result);
    int refusedStatus = noMessageStatus(result);
    if (refusedStatus > 0) {
      log.warn("Inbox confirm: operation '{}' was refused with status {} and no message; body: {}",
          failedId(result), refusedStatus, bodyForLog(result));
      Object[] refused = new Object[step.size() * 2 + 2];
      int r = 0;
      for (Map.Entry<String, Object> entry : step.entrySet()) {
        refused[r++] = entry.getKey();
        refused[r++] = entry.getValue();
      }
      refused[r++] = InvoiceInboxFailureDetail.P_STATUS;
      refused[r] = refusedStatus;
      return InvoiceInboxFailureDetail.of(InvoiceInboxFailureDetail.STEP_REFUSED_STATUS, refused);
    }
    Object[] params = new Object[step.size() * 2 + 6];
    int i = 0;
    for (Map.Entry<String, Object> entry : step.entrySet()) {
      params[i++] = entry.getKey();
      params[i++] = entry.getValue();
    }
    if (reason.contains("Search Key") && reason.contains("unique")) {
      return InvoiceInboxFailureDetail.of(InvoiceInboxFailureDetail.SEARCH_KEY_EXISTS,
          java.util.Arrays.copyOf(params, i));
    }
    List<String> missing = missingOf(result);
    // Only under the structured rule: with the flag off the failure stays the generic step_failed
    // with the handler's own text, exactly as before ETP-6361.
    if (InvoiceInboxFailureDetail.STEP_VENDOR_ADDRESS.equals(
        step.get(InvoiceInboxFailureDetail.P_STEP))
        && InvoiceInboxApplyVendorAddress.structuredEnabled()) {
      List<String> required = missing.isEmpty() ? InvoiceInboxAddressGap.requiredIn(reason)
          : missing;
      if (!required.isEmpty()) {
        // the address handler refused required fields: report them as the review names them
        return InvoiceInboxAddressGap.incomplete(required);
      }
    }
    params[i++] = InvoiceInboxFailureDetail.P_REASON;
    params[i++] = reason;
    params[i++] = InvoiceInboxFailureDetail.P_MISSING;
    // an empty list stays out of the params, exactly as the former null did
    params[i++] = missing.isEmpty() ? null : missing;
    params[i++] = InvoiceInboxFailureDetail.P_MESSAGE_KEYS;
    List<String> keys = messageKeysOf(result);
    params[i] = keys.isEmpty() ? null : keys;
    return InvoiceInboxFailureDetail.of(InvoiceInboxFailureDetail.STEP_FAILED, params);
  }

  private static String productName(JSONArray ops, String id) {
    for (int i = 0; i < ops.length(); i++) {
      JSONObject op = ops.optJSONObject(i);
      if (op != null && id.equals(op.optString("id"))) {
        return op.optJSONObject("body").optString("name", id);
      }
    }
    return id;
  }

  /** The names of the missing fields the failed operation reported; empty when none. */
  private static List<String> missingOf(JSONObject failure) {
    JSONObject error = failure.optJSONObject(K_ERROR);
    JSONObject detail = error == null ? null : error.optJSONObject(KEY_DETAIL);
    JSONObject nested = detail == null ? null : detail.optJSONObject(K_ERROR);
    JSONArray fields = nested == null ? null : nested.optJSONArray("fields");
    if (fields == null || fields.length() == 0) {
      return new ArrayList<>();
    }
    List<String> names = new ArrayList<>();
    for (int i = 0; i < fields.length(); i++) {
      names.add(fields.optString(i));
    }
    return names;
  }

  /**
   * The AD message keys the failed operation named ({@code error.detail.error.messageKeys}, else
   * {@code error.detail.messageKeys}, else the batch's own {@code error.messageKeys}); empty when none.
   */
  static List<String> messageKeysOf(JSONObject failure) {
    JSONObject error = failure.optJSONObject(K_ERROR);
    JSONObject detail = error == null ? null : error.optJSONObject(KEY_DETAIL);
    JSONObject nested = detail == null ? null : detail.optJSONObject(K_ERROR);
    JSONArray keys = nested == null ? null : nested.optJSONArray(K_MESSAGE_KEYS);
    if (keys == null && detail != null) {
      keys = detail.optJSONArray(K_MESSAGE_KEYS);
    }
    if (keys == null && error != null) {
      keys = error.optJSONArray(K_MESSAGE_KEYS);
    }
    return InvoiceInboxFailureDetail.messageKeysOf(keys);
  }

  /** The reason a batch failure carries: the detail of the operation, else the batch's own. */
  static String reasonOf(JSONObject failure) {
    String reason = operationReason(failure);
    JSONObject error = failure.optJSONObject(K_ERROR);
    if (reason.isEmpty() && error != null) {
      reason = error.optString(K_MESSAGE, "");
    }
    return reason.isEmpty() ? "The creation was refused" : reason;
  }

  /** The message the refused operation itself gave; empty when it gave none. */
  private static String operationReason(JSONObject failure) {
    JSONObject error = failure.optJSONObject(K_ERROR);
    JSONObject detail = error == null ? null : error.optJSONObject(KEY_DETAIL);
    JSONObject nested = detail == null ? null : detail.optJSONObject(K_ERROR);
    String reason = nested != null ? nested.optString(K_MESSAGE, "") : "";
    if (reason.isEmpty() && detail != null) {
      reason = detail.optString(K_MESSAGE, "");
    }
    return reason;
  }

  /**
   * The HTTP status of a refused operation that gave no message of its own, so the only text left
   * is the batch's generic "Operation 'x' rejected by server"; 0 when there is a real message or no
   * status to report.
   */
  static int noMessageStatus(JSONObject failure) {
    if (!operationReason(failure).isEmpty()) {
      return 0;
    }
    JSONObject error = failure.optJSONObject(K_ERROR);
    if (error == null) {
      return 0;
    }
    String message = error.optString(K_MESSAGE, "");
    boolean generic = message.startsWith(BatchService.OPERATION_PREFIX)
        && message.endsWith(BatchService.REJECTED_SUFFIX);
    return generic ? Math.max(0, error.optInt("status", 0)) : 0;
  }

  private static String failedId(JSONObject failure) {
    JSONObject failedAt = failure.optJSONObject(KEY_FAILED_AT);
    return failedAt == null ? "" : failedAt.optString("id", "");
  }

  /** The refused body for the support log: its keys and size only, never its values. */
  private static String bodyForLog(JSONObject failure) {
    JSONObject error = failure.optJSONObject(K_ERROR);
    Object detail = error == null ? null : error.opt(KEY_DETAIL);
    if (!(detail instanceof JSONObject)) {
      return detail == null ? "none" : "non-object, length " + String.valueOf(detail).length();
    }
    List<String> keys = new ArrayList<>();
    java.util.Iterator<?> names = ((JSONObject) detail).keys();
    while (names.hasNext()) {
      keys.add(String.valueOf(names.next()));
    }
    return "keys " + keys + ", length " + detail.toString().length();
  }
}
