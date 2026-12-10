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

import java.util.List;

import javax.servlet.http.HttpServletResponse;

import org.apache.commons.lang3.StringUtils;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Table;

import com.etendoerp.go.schemaforge.NeoErrorClassifier;
import com.etendoerp.go.schemaforge.NeoErrorResponses;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.data.SFSpec;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;

/**
 * The record whose custom fields are read or written one record at a time (ETP-6588), resolved and authorized the
 * way the grid authorizes a page: the window must accept custom fields, the session must have access to it, and the
 * record must be a readable row of that window ({@link AttributeTargetResolver}), never trusted by id alone.
 *
 * <p>An instance holds either the resolved target or the refusal to answer instead, never both.</p>
 */
final class AttributeRecordTarget {

  /** The message of a record that does not exist or is not readable: the same for both, so no row is revealed. */
  static final String RECORD_NOT_FOUND = "Record not found";

  private final SFSpec spec;
  private final Table table;
  private final BaseOBObject record;
  private final NeoResponse refusal;

  private AttributeRecordTarget(SFSpec spec, Table table, BaseOBObject record, NeoResponse refusal) {
    this.spec = spec;
    this.table = table;
    this.record = record;
    this.refusal = refusal;
  }

  private static AttributeRecordTarget refused(NeoResponse refusal) {
    return new AttributeRecordTarget(null, null, null, refusal);
  }

  /**
   * Resolves a record of a window that accepts custom fields.
   *
   * <ul>
   *   <li>a window outside {@link CustomFieldTargets}: {@code windowStatus} {@code custom_fields_window_not_allowed};</li>
   *   <li>no access to the window for {@code httpMethod}: 403 {@code forbidden};</li>
   *   <li>no such record in the readable clients and organizations: 404 {@value #RECORD_NOT_FOUND}, the same answer
   *       for a missing id and for another tenant's;</li>
   *   <li>a readable record of the same table that is not a row of the window (a purchase order for Sales Order):
   *       422 {@code custom_field_record_outside_window}.</li>
   * </ul>
   * Pending writes are flushed first, so a record created earlier in the same transaction is found.
   *
   * @param specName     the window (NEO spec) name
   * @param recordId     the record id
   * @param httpMethod   the method the window access is checked for ({@code GET} to read, {@code PUT} to write)
   * @param windowStatus the status of the window refusal (400 for a read parameter, 422 for a write)
   * @return the target, or a target holding the refusal
   */
  static AttributeRecordTarget resolve(String specName, String recordId, String httpMethod, int windowStatus) {
    SFSpec spec = CustomFieldTargets.isAllowed(specName) ? CustomFieldTargets.spec(specName) : null;
    if (spec == null || CustomFieldTargets.header(spec) == null) {
      return refused(CustomFieldTargets.windowNotAllowed(windowStatus));
    }
    if (spec.getADWindow() == null || !NeoAccessHelper.hasWindowAccess(spec.getADWindow().getId(), httpMethod)) {
      return refused(NeoErrorResponses.toResponse(HttpServletResponse.SC_FORBIDDEN, NeoErrorClassifier.CODE_FORBIDDEN,
          "Access denied to spec for current role", null));
    }
    Table table = CustomFieldTargets.table(spec);
    String clientId = OBContext.getOBContext().getCurrentClient().getId();
    List<String> orgs = AttributeTargetResolver.readableOrganizations();
    OBDal.getInstance().flush();
    BaseOBObject record = AttributeTargetResolver.findTargetRecord(table, recordId, clientId, orgs,
        CustomFieldTargets.windowFilter(spec));
    if (record != null) {
      return new AttributeRecordTarget(spec, table, record, null);
    }
    if (StringUtils.isNotBlank(CustomFieldTargets.windowFilter(spec))
        && AttributeTargetResolver.findTargetRecord(table, recordId, clientId, orgs, null) != null) {
      return refused(NeoErrorResponses.toResponse(CustomFieldTargets.HTTP_UNPROCESSABLE, CustomFieldTargets.CODE_RECORD_OUTSIDE_WINDOW,
          NeoMessageText.text(CustomFieldTargets.MSG_RECORD_OUTSIDE_WINDOW),
          List.of(CustomFieldTargets.MSG_RECORD_OUTSIDE_WINDOW)));
    }
    return refused(NeoResponse.error(HttpServletResponse.SC_NOT_FOUND, RECORD_NOT_FOUND));
  }

  /**
   * The refusal of a write on a record that is not editable (a document out of draft).
   *
   * @return 422 {@code business_rule} with {@code messageKeys = [ETGO_CustomFieldRecordNotEditable]}, the answer the
   *     value event handler gives on the single-value endpoint
   */
  static NeoResponse notEditable() {
    return NeoErrorResponses.toResponse(CustomFieldTargets.HTTP_UNPROCESSABLE, NeoErrorClassifier.CODE_BUSINESS_RULE,
        NeoMessageText.text(ConfigurableAttributeRules.MSG_RECORD_NOT_EDITABLE),
        List.of(ConfigurableAttributeRules.MSG_RECORD_NOT_EDITABLE));
  }

  /** @return the refusal to answer instead of serving the record, or {@code null} when it resolved */
  NeoResponse refusal() {
    return refusal;
  }

  /** @return the record's window */
  SFSpec spec() {
    return spec;
  }

  /** @return the AD table of the window's header */
  Table table() {
    return table;
  }

  /** @return the record */
  BaseOBObject record() {
    return record;
  }

  /**
   * @return whether the record's custom fields can be written now, by its window's lock rule
   *     ({@link AttributeTargetResolver#isEditable})
   */
  boolean editable() {
    return AttributeTargetResolver.isEditable(record, CustomFieldTargets.lock(spec.getName()));
  }
}
