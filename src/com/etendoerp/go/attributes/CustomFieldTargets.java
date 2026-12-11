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

package com.etendoerp.go.attributes;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.hibernate.criterion.Restrictions;
import org.openbravo.base.exception.OBException;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.ui.Tab;

import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.MessageKeyedException;
import com.etendoerp.go.schemaforge.NeoErrorResponses;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * The windows that accept custom fields (ETP-6587). A custom field belongs to the window (NEO spec)
 * it was created in, not to the table: {@code C_Order} backs sales-order, purchase-order and
 * sales-quotation, and a field of one must never show up in another.
 *
 * <p>The list is explicit and versioned on purpose: only the header (master) entity of a main menu
 * window, never a child tab, never an accounting or configuration table. Adding a window is a code
 * change reviewed like any other. Each spec maps to its header entity name, so resolving the target
 * never guesses between several level-0 entities.</p>
 *
 * <p>The window a record belongs to is told apart structurally, by the HQL where clause of the
 * header AD tab ({@code e.salesTransaction=true ...} on Sales Order), never by naming a spec in
 * shared code.</p>
 */
public final class CustomFieldTargets {

  /** The {@code error.code} of a custom-fields request on a window that does not accept them. */
  public static final String CODE_WINDOW_NOT_ALLOWED = "custom_fields_window_not_allowed";

  /** The message key of that refusal ({@code neo_hints_*.properties}). */
  public static final String MSG_WINDOW_NOT_ALLOWED = "ETGO_CustomFieldsWindowNotAllowed";

  /** HTTP 422: the status of every keyed custom-field refusal (the servlet API has no constant for it). */
  public static final int HTTP_UNPROCESSABLE = 422;

  /** The {@code error.code} of a value write for a record outside the definition's window. */
  public static final String CODE_RECORD_OUTSIDE_WINDOW = "custom_field_record_outside_window";

  /** The message key of that refusal ({@code neo_hints_*.properties}). */
  public static final String MSG_RECORD_OUTSIDE_WINDOW = "ETGO_CustomFieldsRecordOutsideWindow";

  /** The header entity name shared by the specs whose master entity is called {@code header}. */
  private static final String HEADER_ENTITY = "header";

  /** Allowed spec name to its header entity name, in menu order. */
  static final Map<String, String> HEADER_ENTITY_BY_SPEC;

  /** Allowed spec name to the rule that locks its records' custom fields (ETP-6588, review W1). */
  private static final Map<String, CustomFieldLock> LOCK_BY_SPEC;

  /**
   * ETP-6693: a {@link CustomFieldLock#PROCESSED} window to the button column whose process completes its records,
   * the one {@link CustomFieldsCompletionGuard} checks the mandatory fields before. A {@code DOCUMENT} window
   * completes through its DocAction ({@code CO}); a {@code NONE} window is never completed.
   */
  private static final Map<String, String> COMPLETION_BUTTON_BY_SPEC;

  /** The standard "Process now" button column of an inventory document. */
  private static final String PROCESSING_BUTTON = "Processing";
  /** The Process Payment button column of a payment (Advanced Payables and Receivables). */
  private static final String PROCESS_PAYMENT_BUTTON = "EM_APRM_Process_Payment";

  static {
    Map<String, String> m = new LinkedHashMap<>();
    Map<String, CustomFieldLock> locks = new LinkedHashMap<>();
    Map<String, String> buttons = new LinkedHashMap<>();
    // Lock rules: DOCUMENT = DocStatus + Processed, PROCESSED = Processed only (no DocStatus column; payments keep
    // their lifecycle in Status, which is Processed=N only at RPAP), NONE = masters, assets and projects, whose
    // Processed flag is no lifecycle the user sees as "closed" (decision 2026-12-10).
    // People / Inventory masters (validated 2026-12-04)
    allow(m, locks, "contacts", "businessPartner", CustomFieldLock.NONE);
    allow(m, locks, "product", "product", CustomFieldLock.NONE);
    allow(m, locks, "business-partner-category", "businessPartnerCategory", CustomFieldLock.NONE);
    allow(m, locks, "product-category", "productCategory", CustomFieldLock.NONE);
    allow(m, locks, "price-list", "priceList", CustomFieldLock.NONE);
    allow(m, locks, "warehouse", "warehouse", CustomFieldLock.NONE);
    // Sales
    allow(m, locks, "sales-quotation", "quotation", CustomFieldLock.DOCUMENT);
    allow(m, locks, "sales-order", HEADER_ENTITY, CustomFieldLock.DOCUMENT);
    allow(m, locks, "goods-shipment", "goodsShipment", CustomFieldLock.DOCUMENT);
    allow(m, locks, "return-material-receipt", "returnMaterialReceipt", CustomFieldLock.DOCUMENT);
    allow(m, locks, "sales-invoice", HEADER_ENTITY, CustomFieldLock.DOCUMENT);
    allow(m, locks, "return-from-customer", "customerReturn", CustomFieldLock.DOCUMENT);
    // Purchases
    allow(m, locks, "purchase-order", HEADER_ENTITY, CustomFieldLock.DOCUMENT);
    allow(m, locks, "goods-receipt", "goodsReceipt", CustomFieldLock.DOCUMENT);
    allow(m, locks, "return-to-vendor-shipment", "returnToVendorShipment", CustomFieldLock.DOCUMENT);
    allow(m, locks, "purchase-invoice", HEADER_ENTITY, CustomFieldLock.DOCUMENT);
    allow(m, locks, "return-to-vendor", HEADER_ENTITY, CustomFieldLock.DOCUMENT);
    // Inventory documents
    allowProcessed(m, locks, buttons, "goods-movements", "movement", PROCESSING_BUTTON);
    allowProcessed(m, locks, buttons, "internal-consumption", "internalConsumption", PROCESSING_BUTTON);
    allowProcessed(m, locks, buttons, "physical-inventory", "inventory", PROCESSING_BUTTON);
    // Treasury documents and masters
    allowProcessed(m, locks, buttons, "payment-in", "finPayment", PROCESS_PAYMENT_BUTTON);
    allowProcessed(m, locks, buttons, "payment-out", HEADER_ENTITY, PROCESS_PAYMENT_BUTTON);
    allow(m, locks, "financial-account", "account", CustomFieldLock.NONE);
    allow(m, locks, "payment-term", HEADER_ENTITY, CustomFieldLock.NONE);
    // Finance masters / projects
    allow(m, locks, "assets", "assets", CustomFieldLock.NONE);
    allow(m, locks, "service-project", "serviceProject", CustomFieldLock.NONE);
    allow(m, locks, "asset-group", "assetCategory", CustomFieldLock.NONE);
    allow(m, locks, "cost-center", "costCenter", CustomFieldLock.NONE);
    HEADER_ENTITY_BY_SPEC = java.util.Collections.unmodifiableMap(m);
    LOCK_BY_SPEC = java.util.Collections.unmodifiableMap(locks);
    COMPLETION_BUTTON_BY_SPEC = java.util.Collections.unmodifiableMap(buttons);
  }

  /** Declares a {@link CustomFieldLock#PROCESSED} window with the button column that completes its records. */
  private static void allowProcessed(Map<String, String> m, Map<String, CustomFieldLock> locks,
      Map<String, String> buttons, String spec, String entity, String completionButton) {
    allow(m, locks, spec, entity, CustomFieldLock.PROCESSED);
    buttons.put(spec, completionButton);
  }

  /**
   * The button column whose process completes the records of a {@link CustomFieldLock#PROCESSED} window (ETP-6693).
   *
   * @param specName an allowed spec name, or {@code null}
   * @return the button's database column name, or {@code null} for a window that is not {@code PROCESSED}
   */
  public static String completionButton(String specName) {
    return specName == null ? null : COMPLETION_BUTTON_BY_SPEC.get(specName);
  }

  /** Declares one window: its header entity and its lock rule, together so neither map can miss a spec. */
  private static void allow(Map<String, String> m, Map<String, CustomFieldLock> locks, String spec, String entity,
      CustomFieldLock lock) {
    m.put(spec, entity);
    locks.put(spec, lock);
  }

  private CustomFieldTargets() {
  }

  /** @return the allowed spec names, in menu order */
  public static Iterable<String> allowedSpecs() {
    return HEADER_ENTITY_BY_SPEC.keySet();
  }

  /**
   * The rule that locks the custom fields of a window's records.
   *
   * @param specName an allowed spec name
   * @return its declared rule; {@link CustomFieldLock#DOCUMENT}, the strictest, for a name outside the allowlist
   */
  public static CustomFieldLock lock(String specName) {
    CustomFieldLock lock = specName == null ? null : LOCK_BY_SPEC.get(specName);
    return lock == null ? CustomFieldLock.DOCUMENT : lock;
  }

  /**
   * Whether custom fields can be created in this spec.
   *
   * @param specName the NEO spec name, or {@code null}
   * @return true when the spec is one of the allowed windows
   */
  public static boolean isAllowed(String specName) {
    return specName != null && HEADER_ENTITY_BY_SPEC.containsKey(specName);
  }

  /**
   * Whether custom fields can be created in this spec.
   *
   * @param spec the NEO spec, or {@code null}
   * @return true when the spec's name is one of the allowed windows
   */
  public static boolean isAllowed(SFSpec spec) {
    return spec != null && isAllowed(spec.getName());
  }

  /**
   * Whether the request reads the header entity of an allowed window, the only lists where attribute
   * parameters make sense.
   *
   * @param context the NEO request, or {@code null}
   * @return true when the request's spec is allowed and its entity is that spec's header entity
   */
  public static boolean isHeaderRequest(NeoContext context) {
    return context != null && isAllowed(context.getSpecName())
        && HEADER_ENTITY_BY_SPEC.get(context.getSpecName()).equals(context.getEntityName());
  }

  /**
   * The refusal of a custom-fields request on a window (or a child entity) that does not accept them:
   * {@code status} with {@code error.code = custom_fields_window_not_allowed} and
   * {@code messageKeys = [ETGO_CustomFieldsWindowNotAllowed]}.
   *
   * @param status the HTTP status of the refusal (400 for a read parameter, 422 for a write)
   * @return the error response
   */
  public static NeoResponse windowNotAllowed(int status) {
    return NeoErrorResponses.toResponse(status, CODE_WINDOW_NOT_ALLOWED,
        NeoMessageText.text(MSG_WINDOW_NOT_ALLOWED), List.of(MSG_WINDOW_NOT_ALLOWED));
  }

  /**
   * Refuses a custom-fields request that does not read the header entity of an allowed window.
   *
   * @param context the NEO request
   * @return {@code null} for the header list of an allowed window, otherwise a 400 {@link #windowNotAllowed}
   */
  public static NeoResponse refusalUnlessHeaderRequest(NeoContext context) {
    return isHeaderRequest(context) ? null : windowNotAllowed(400);
  }

  /**
   * The refusal of a value write whose record is not a record of the definition's window, e.g. a purchase order
   * for a Sales Order field: 422 {@code custom_field_record_outside_window}. A write without both ids, or naming a
   * definition the caller cannot read, is left to the default handling and {@code AttributeValueEventHandler}, which
   * enforces the same rule as a backstop. Pending writes are flushed first, so a record created earlier in the same
   * transaction is found.
   *
   * @param definitionId the id of the value's definition, or blank
   * @param recordId     the id of the record the value is written for, or blank
   * @return the 422 response, or {@code null} when the write may proceed
   */
  public static NeoResponse refusalIfRecordOutsideWindow(String definitionId, String recordId) {
    if (StringUtils.isBlank(definitionId) || StringUtils.isBlank(recordId)) {
      return null;
    }
    ETGOAttrDef definition = OBDal.getInstance().get(ETGOAttrDef.class, definitionId);
    if (definition == null || definition.getSpec() == null || definition.getTable() == null) {
      return null;
    }
    // ETP-6588: the session runs with FlushMode.COMMIT, so a record created earlier in the same transaction (a NEO
    // batch that writes the record and its values) is invisible to the lookup until flushed.
    OBDal.getInstance().flush();
    boolean inWindow = AttributeTargetResolver.findTargetRecord(definition.getTable(), recordId,
        definition.getClient().getId(), AttributeTargetResolver.readableOrganizations(),
        windowFilter(definition.getSpec())) != null;
    return inWindow ? null : NeoErrorResponses.toResponse(HTTP_UNPROCESSABLE, CODE_RECORD_OUTSIDE_WINDOW,
        NeoMessageText.text(MSG_RECORD_OUTSIDE_WINDOW), List.of(MSG_RECORD_OUTSIDE_WINDOW));
  }

  /**
   * Loads an active spec by name.
   *
   * @param specName the NEO spec name, or blank
   * @return the active spec of this name, or {@code null}
   */
  public static SFSpec spec(String specName) {
    if (StringUtils.isBlank(specName)) {
      return null;
    }
    OBContext.setAdminMode(true);
    try {
      OBCriteria<SFSpec> criteria = OBDal.getInstance().createCriteria(SFSpec.class);
      criteria.add(Restrictions.eq(SFSpec.PROPERTY_NAME, specName));
      criteria.add(Restrictions.eq(SFSpec.PROPERTY_ISACTIVE, true));
      criteria.setMaxResults(1);
      return (SFSpec) criteria.uniqueResult();
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * The header entity of an allowed spec.
   *
   * @param spec the NEO spec, or {@code null}
   * @return the active header entity with its AD tab, or {@code null} when the spec is not allowed
   *     or its header is missing
   */
  public static SFEntity header(SFSpec spec) {
    if (!isAllowed(spec)) {
      return null;
    }
    OBContext.setAdminMode(true);
    try {
      OBCriteria<SFEntity> criteria = OBDal.getInstance().createCriteria(SFEntity.class);
      criteria.add(Restrictions.eq(SFEntity.PROPERTY_ETGOSFSPEC, spec));
      criteria.add(Restrictions.eq(SFEntity.PROPERTY_NAME, HEADER_ENTITY_BY_SPEC.get(spec.getName())));
      criteria.add(Restrictions.eq(SFEntity.PROPERTY_ISACTIVE, true));
      criteria.setMaxResults(1);
      SFEntity header = (SFEntity) criteria.uniqueResult();
      return header == null || header.getADTab() == null || header.getADTab().getTable() == null
          ? null
          : header;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * The AD table of an allowed spec's header, the table a definition is derived to.
   *
   * @param spec the definition's NEO spec
   * @return the AD table of the spec's header tab
   * @throws MessageKeyedException ({@value #MSG_WINDOW_NOT_ALLOWED}) when the spec is not allowed or has no usable header
   */
  public static Table table(SFSpec spec) {
    SFEntity header = header(spec);
    if (header == null) {
      throw MessageKeyedException.withArgs(MSG_WINDOW_NOT_ALLOWED);
    }
    return header.getADTab().getTable();
  }

  /**
   * The window filter of an allowed spec: its header tab's HQL where clause over alias {@code e},
   * or {@code null} when the window has none (it owns every row of its table).
   *
   * @param spec the NEO spec
   * @return the header tab's HQL where clause, or {@code null}
   * @throws MessageKeyedException ({@value #MSG_WINDOW_NOT_ALLOWED}) when the spec is not allowed or has no usable header
   * @throws OBException when the clause carries {@code @token@} placeholders, which a header-level
   *     check cannot resolve; failing closed keeps a record of another window out
   */
  public static String windowFilter(SFSpec spec) {
    SFEntity header = header(spec);
    if (header == null) {
      throw MessageKeyedException.withArgs(MSG_WINDOW_NOT_ALLOWED);
    }
    return windowFilter(header.getADTab());
  }

  /**
   * The header-tab where clause of {@link #windowFilter(SFSpec)}, for a tab already at hand.
   *
   * @param tab the header AD tab, or {@code null}
   * @return the tab's HQL where clause over alias {@code e}, or {@code null} when it has none
   * @throws OBException when the clause carries {@code @token@} placeholders
   */
  public static String windowFilter(Tab tab) {
    String where = tab == null ? null : tab.getHqlwhereclause();
    if (StringUtils.isBlank(where)) {
      return null;
    }
    if (where.contains("@")) {
      throw new OBException("The window filter of this window cannot be applied to custom fields");
    }
    return where;
  }
}
