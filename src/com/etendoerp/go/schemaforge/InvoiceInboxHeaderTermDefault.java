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

import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.criterion.MatchMode;
import org.hibernate.criterion.Restrictions;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Column;

import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFField;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * The payment term the purchase invoice header would show by default (ETP-6360): what the
 * {@code purchase-invoice} header {@code /defaults} resolves for its payment term field, for the
 * organization of an inbox document. It is the last step of the inbox's choice when neither the
 * supplier nor the client has a default term, so the inbox shows the same term the purchase
 * invoice window does.
 *
 * <p>The resolution itself is {@link NeoSingleFieldDefault}, the endpoint's own chain; this class
 * only finds the field and builds the context. It returns an id, never a term: the caller still
 * checks the term against the client, the organization tree and the inbox's own rules.</p>
 */
final class InvoiceInboxHeaderTermDefault {
  private static final Logger log = LogManager.getLogger(InvoiceInboxHeaderTermDefault.class);
  private static final String SPEC = "purchase-invoice";
  private static final String ENTITY = "Header";
  private static final String COLUMN = "C_PaymentTerm_ID";
  private static final String ORGANIZATION = "organization";

  private InvoiceInboxHeaderTermDefault() {
  }

  /**
   * The id of the term the purchase invoice header defaults give a record of the document's
   * organization.
   *
   * @param row the inbox document
   * @return the term id, or {@code null} when the header shows none (or it cannot be resolved)
   */
  static String termId(IncomingDocument row) {
    if (row.getOrganization() == null) {
      return null;
    }
    OBContext.setAdminMode(true);
    try {
      SFSpec spec = NeoServletSupport.findSpec(SPEC);
      SFEntity entity = spec == null ? null : header(spec.getId());
      SFField field = entity == null ? null : paymentTermField(entity.getId());
      if (field == null || entity.getADTab() == null) {
        return null;
      }
      NeoContext ctx = NeoContext.builder().specName(SPEC).entityName(ENTITY).httpMethod("GET")
          .adTab(entity.getADTab()).sfEntity(entity).obContext(OBContext.getOBContext())
          .requestBody(new JSONObject().put(ORGANIZATION, row.getOrganization().getId()))
          .endpointType(NeoEndpointType.DEFAULTS).build();
      Object id = NeoSingleFieldDefault.resolve(ctx, field, null);
      return id == null ? null : id.toString();
    } catch (Exception e) {
      log.warn("Invoice inbox could not resolve the purchase invoice default payment term: {}",
          e.getClass().getSimpleName());
      log.debug("Purchase invoice default payment term failure: {}", e.getMessage(), e);
      return null;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private static SFEntity header(String specId) {
    OBCriteria<SFEntity> criteria = OBDal.getInstance().createCriteria(SFEntity.class);
    criteria.add(Restrictions.eq(SFEntity.PROPERTY_ETGOSFSPEC + ".id", specId));
    criteria.add(Restrictions.ilike(SFEntity.PROPERTY_NAME, ENTITY, MatchMode.EXACT));
    criteria.add(Restrictions.eq(SFEntity.PROPERTY_ISACTIVE, true));
    criteria.add(Restrictions.eq(SFEntity.PROPERTY_ISINCLUDED, true));
    criteria.setMaxResults(1);
    List<SFEntity> found = criteria.list();
    return found.isEmpty() ? null : found.get(0);
  }

  private static SFField paymentTermField(String entityId) {
    OBCriteria<SFField> criteria = OBDal.getInstance().createCriteria(SFField.class);
    criteria.add(Restrictions.eq(SFField.PROPERTY_ETGOSFENTITY + ".id", entityId));
    criteria.add(Restrictions.eq(SFField.PROPERTY_ISACTIVE, true));
    criteria.add(Restrictions.eq(SFField.PROPERTY_ISINCLUDED, true));
    criteria.createAlias(SFField.PROPERTY_ADCOLUMN, "col");
    criteria.add(Restrictions.eq("col." + Column.PROPERTY_DBCOLUMNNAME, COLUMN));
    criteria.setMaxResults(1);
    List<SFField> found = criteria.list();
    return found.isEmpty() ? null : found.get(0);
  }
}
