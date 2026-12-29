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

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.model.common.businesspartner.Location;

/**
 * The questions the invoice inbox asks about the locations of an existing vendor (ETP-6843 CP-01), apart
 * from {@link PurchaseInvoiceOcrLookups} so that class stays within the size Sonar allows. Every method
 * is total: a failure is logged (class name only) and answers the safe value, which never lets an
 * address be created.
 */
abstract class PurchaseInvoiceVendorAddressLookups extends PurchaseInvoicePricingLookups {

  private static final Logger log = LogManager.getLogger(PurchaseInvoiceVendorAddressLookups.class);

  @Override
  public boolean vendorOrganizationWritable(String vendorId) {
    return InvoiceInboxVendorAddressRefresh.vendorWritable(vendorId);
  }

  @Override
  public boolean vendorHasActiveLocation(String vendorId) {
    if (StringUtils.isBlank(vendorId)) {
      return true;
    }
    try {
      OBQuery<Location> query = OBDal.getInstance().createQuery(Location.class,
          "as l where l.businessPartner.id = :vendor and l.active = true"
              + " and l.client.id in (:clients) and l.organization.id in (:orgs)");
      query.setNamedParameter("vendor", vendorId);
      query.setNamedParameter("clients", Arrays.asList(
          OBContext.getOBContext().getReadableClients()));
      // the same organization visibility as vendorAddress (the invoice header's selector: the readable
      // organizations of the user plus "*"): a location the user cannot see must not be reported as
      // an existing address that is merely not bill-to (ETP-6843)
      Set<String> orgs = new LinkedHashSet<>(Arrays.asList(
          OBContext.getOBContext().getReadableOrganizations()));
      orgs.add("0");
      query.setNamedParameter("orgs", orgs);
      query.setMaxResult(1);
      return !query.list().isEmpty();
    } catch (RuntimeException e) {
      log.warn("OCR vendor locations lookup failed: {}", e.getClass().getSimpleName());
      return true;
    }
  }
}
