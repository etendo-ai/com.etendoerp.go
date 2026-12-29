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
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.enterprise.DocumentType;

import com.etendoerp.go.schemaforge.util.AccountingDimensionActivation;
import com.etendoerp.go.schemaforge.util.NeoAdminMode;

/**
 * Keeps the project and cost center of the sales and purchase documents (order and invoice, header
 * and lines) out of NEO — schema and writes — while the dimension is deactivated in the accounting
 * schema, as the UI keeps them out of the form (ETP-6413; purchase documents ETP-6709).
 *
 * <p><b>Why.</b> The window hides both fields with the display logic {@code @ACCT_DIMENSION_DISPLAY@}
 * (ETP-4529), which only the {@code evaluate-display} sub-endpoint evaluates. {@code etendo_schema}
 * and the CRUD/MCP write path never consulted it, so an agent saw the fields as editable and could
 * store a value the UI would never offer.</p>
 *
 * <p><b>Rule.</b> The decision is {@link AccountingDimensionActivation}'s, the one the display
 * logic uses. When a dimension is inactive:</p>
 * <ul>
 *   <li>{@link #withheldFields} lists it, and {@code etendo_schema} leaves the field out;</li>
 *   <li>{@link #checkWrite} refuses a create/update that sets it to a value with a 422 naming the
 *       field. Sending the stored value back, {@code null} or blank is not a change and passes, so
 *       a record that already carries a value keeps saving; reads are untouched.</li>
 * </ul>
 * When the dimension is active nothing here acts: the processed-order lock
 * ({@link ProcessedOrderDimensionFence}) and the completed-invoice rules
 * ({@link CompletedInvoiceWriteFence}) keep deciding on their own.
 *
 * <p><b>Placement.</b> Document customization support, called only from the sales and purchase
 * order and invoice handlers, which pass what is specific to them (the document base types, the
 * line's parent property). Fails open when the record or the configuration cannot be read, like the
 * other fences of this package.</p>
 *
 * <p>Scope limits: follow-up: Withhold other inactive accounting dimensions and documents; agents
 * cannot read the dimension activation: follow-up: Expose accounting schema dimension activation
 * in etendo_discover; a sales invoice still showing the fields: follow-up: Investigate sales
 * invoice dimensions shown while inactive.</p>
 */
final class InactiveDimensionFence {

  private static final Logger log = LogManager.getLogger(InactiveDimensionFence.class);

  /** Dimension property -> accounting element type, in display order. */
  static final Map<String, String> ELEMENT_BY_FIELD = elementByField();

  /** Document base types of the sales order window. */
  static final Set<String> SALES_ORDER_DOC_BASE_TYPES = Set.of("SOO");
  /** Document base types of the sales invoice window: invoice, credit memo, pro forma, return. */
  static final Set<String> SALES_INVOICE_DOC_BASE_TYPES = Set.of("ARI", "ARC", "ARF", "ARI_RM");
  /** Document base types of the purchase order window. */
  static final Set<String> PURCHASE_ORDER_DOC_BASE_TYPES = Set.of("POO");
  /** Document base types of the purchase invoice window: vendor invoice and vendor credit memo. */
  static final Set<String> PURCHASE_INVOICE_DOC_BASE_TYPES = Set.of("API", "APC");

  static final String CODE_DIMENSION_INACTIVE = "accounting_dimension_inactive";
  /** Stable identity sent in {@code messageKeys}; plain string, as in the sibling fences. */
  static final String MSG_DIMENSION_INACTIVE = "ETGO_AccountingDimensionInactive";

  static final String HINT_ACTIVATE = "Omit the field, or activate the dimension in the accounting "
      + "schema (Ledger Configuration) first.";

  private static final String PROP_TRANSACTION_DOCUMENT = "transactionDocument";
  private static final String KEY_PARENT_ID = "parentId";

  private InactiveDimensionFence() {
  }

  private static Map<String, String> elementByField() {
    Map<String, String> map = new LinkedHashMap<>();
    map.put("project", "PJ");
    map.put("costcenter", "CC");
    return java.util.Collections.unmodifiableMap(map);
  }

  // ---------------------------------------------------------------------------
  // Schema
  // ---------------------------------------------------------------------------

  /**
   * The dimension properties {@code etendo_schema} must not list for the caller right now.
   *
   * @param entityName   the DAL entity of the record (selects the level of a centrally maintained
   *                     client's configuration)
   * @param docBaseTypes the document base types the entity can carry, e.g. {@code SOO}
   * @return the inactive properties, empty when all are active or when it cannot be told
   */
  static Set<String> withheldFields(String entityName, Collection<String> docBaseTypes) {
    try {
      Entity entity = ModelProvider.getInstance().getEntity(entityName);
      return propertiesOf(AccountingDimensionActivation.inactiveElements(
          ELEMENT_BY_FIELD.values(), entity.getTableId(), docBaseTypes));
    } catch (RuntimeException e) {
      log.warn("Could not resolve the inactive accounting dimensions of {}: {}", entityName,
          e.getMessage());
      return java.util.Collections.emptySet();
    }
  }

  private static Set<String> propertiesOf(Set<String> elementTypes) {
    Set<String> fields = new java.util.LinkedHashSet<>();
    for (Map.Entry<String, String> entry : ELEMENT_BY_FIELD.entrySet()) {
      if (elementTypes.contains(entry.getValue())) {
        fields.add(entry.getKey());
      }
    }
    return fields;
  }

  // ---------------------------------------------------------------------------
  // Write
  // ---------------------------------------------------------------------------

  /**
   * Fences a create or update of an order or invoice header or line.
   *
   * @param context        the request
   * @param docBaseTypes   the document base types the entity can carry, used when the record's own
   *                       document type is not known (a create without one)
   * @param parentProperty the line's property naming its header ({@code salesOrder},
   *                       {@code invoice}), or {@code null} for a header
   * @return a 422 naming the refused fields, or {@code null} to let the write run
   */
  static NeoResponse checkWrite(NeoContext context, Collection<String> docBaseTypes,
      String parentProperty) {
    if (!isWrite(context) || context.getAdTab() == null) {
      return null;
    }
    try {
      String tableId = context.getAdTab().getTable().getId();
      BaseOBObject persisted = readPersisted(tableId, context.getRecordId());
      JSONObject values = valuesOf(context.getRequestBody(), persisted);
      List<String> setting = fieldsSetToAValue(persisted, values);
      if (setting.isEmpty()) {
        return null;
      }
      BaseOBObject document = parentProperty == null ? persisted
          : parentOf(persisted, values, parentProperty,
              ModelProvider.getInstance().getEntityByTableId(tableId));
      String docBaseType = docBaseTypeOf(document, parentProperty == null ? values : null);
      Collection<String> candidates = docBaseType != null ? List.of(docBaseType) : docBaseTypes;
      Set<String> inactive = propertiesOf(AccountingDimensionActivation
          .inactiveElements(elementsOf(setting), tableId, candidates));
      List<String> refused = new ArrayList<>(setting);
      refused.retainAll(inactive);
      return refused.isEmpty() ? null : reject(refused);
    } catch (RuntimeException | JSONException e) {
      log.warn("Could not evaluate the inactive-dimension fence for {}/{}: {}",
          context.getSpecName(), context.getEntityName(), e.getMessage());
      return null;
    }
  }

  /** The 422, in the shape of the sibling fences. */
  static NeoResponse reject(List<String> refused) throws JSONException {
    return CompletedInvoiceWriteFence.reject(CODE_DIMENSION_INACTIVE, MSG_DIMENSION_INACTIVE,
        refused, null, null,
        "@fields@ cannot be set: the accounting dimension is not active in the accounting schema.",
        HINT_ACTIVATE);
  }

  /**
   * The dimension properties of {@code values} that would store a value: non-blank, and different
   * from the stored one when the record already exists.
   */
  static List<String> fieldsSetToAValue(BaseOBObject persisted, JSONObject values) {
    List<String> setting = new ArrayList<>();
    for (String field : ELEMENT_BY_FIELD.keySet()) {
      if (!values.has(field) || isBlank(values.opt(field))) {
        continue;
      }
      if (persisted == null || !CompletedInvoiceWriteFence.sameValue(persisted.get(field),
          values.opt(field))) {
        setting.add(field);
      }
    }
    return setting;
  }

  /** Blank as the write path reads it: null, JSON null, empty text, or an object without an id. */
  static boolean isBlank(Object sent) {
    if (sent == null || JSONObject.NULL.equals(sent)) {
      return true;
    }
    if (sent instanceof JSONObject) {
      return isBlank(((JSONObject) sent).opt("id"));
    }
    return StringUtils.isBlank(String.valueOf(sent));
  }

  private static List<String> elementsOf(List<String> fields) {
    List<String> elements = new ArrayList<>();
    for (String field : fields) {
      elements.add(ELEMENT_BY_FIELD.get(field));
    }
    return elements;
  }

  private static boolean isWrite(NeoContext context) {
    if (context == null || !NeoEndpointType.CRUD.equals(context.getEndpointType())
        || context.getRequestBody() == null) {
      return false;
    }
    String method = context.getHttpMethod();
    boolean update = "PATCH".equals(method) || "PUT".equals(method);
    return "POST".equals(method) || (update && StringUtils.isNotBlank(context.getRecordId()));
  }

  private static JSONObject valuesOf(JSONObject body, BaseOBObject persisted) {
    JSONObject data = body.optJSONObject("data");
    boolean wrapped = data != null && (persisted == null || !persisted.getEntity().hasProperty("data"));
    return wrapped ? data : body;
  }

  // ---------------------------------------------------------------------------
  // Reads (admin mode, fail open on error)
  // ---------------------------------------------------------------------------

  private static BaseOBObject readPersisted(String tableId, String recordId) {
    if (StringUtils.isBlank(recordId)) {
      return null;
    }
    Entity entity = ModelProvider.getInstance().getEntityByTableId(tableId);
    return entity == null ? null : readAdmin(entity.getName(), recordId);
  }

  private static BaseOBObject readAdmin(String entityName, String id) {
    NeoAdminMode.enter();
    try {
      return OBDal.getInstance().get(entityName, id);
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /** The header of a line: the stored line's parent, else the one the create body names. */
  private static BaseOBObject parentOf(BaseOBObject persistedLine, JSONObject values,
      String parentProperty, Entity lineEntity) {
    if (persistedLine != null) {
      Object parent = persistedLine.get(parentProperty);
      return parent instanceof BaseOBObject ? (BaseOBObject) parent : null;
    }
    Object sent = values.has(parentProperty) ? values.opt(parentProperty)
        : values.opt(KEY_PARENT_ID);
    Object id = sent instanceof JSONObject ? ((JSONObject) sent).opt("id") : sent;
    if (isBlank(id)) {
      return null;
    }
    return lineEntity == null ? null
        : readAdmin(lineEntity.getProperty(parentProperty).getTargetEntity().getName(),
            String.valueOf(id));
  }

  /** The base type of the document's type: the body's own choice wins over the stored one. */
  private static String docBaseTypeOf(BaseOBObject document, JSONObject values) {
    Object sent = values != null ? values.opt(PROP_TRANSACTION_DOCUMENT) : null;
    Object typeId = sent instanceof JSONObject ? ((JSONObject) sent).opt("id") : sent;
    DocumentType type = null;
    if (!isBlank(typeId)) {
      NeoAdminMode.enter();
      try {
        type = OBDal.getInstance().get(DocumentType.class, String.valueOf(typeId));
      } finally {
        OBContext.restorePreviousMode();
      }
    } else if (document != null && document.getEntity().hasProperty(PROP_TRANSACTION_DOCUMENT)) {
      Object stored = document.get(PROP_TRANSACTION_DOCUMENT);
      type = stored instanceof DocumentType ? (DocumentType) stored : null;
    }
    return type != null ? StringUtils.trimToNull(type.getDocumentCategory()) : null;
  }
}
