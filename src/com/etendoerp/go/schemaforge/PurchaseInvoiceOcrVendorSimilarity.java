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

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.businesspartner.BusinessPartner;
import org.openbravo.model.common.geography.Region;

import com.etendoerp.go.schemaforge.ocr.OcrLookups;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Party;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.RegionRef;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.ScoredParty;
import com.etendoerp.go.schemaforge.ocr.VendorNameNormalizer;

/**
 * The vendor-side lookups of the invoice inbox that go beyond the purchase invoice's own selectors
 * (ETP-6361): the whole-name similarity search over the vendors, the cached {@code pg_trgm} check it
 * depends on, and the region and country checks of a new vendor's address.
 * {@link PurchaseInvoiceOcrLookups} delegates to this class; every method is total (a failure is
 * logged, class name only, and answers "nothing found").
 */
final class PurchaseInvoiceOcrVendorSimilarity {

  private static final Logger log = LogManager.getLogger(PurchaseInvoiceOcrLookups.class);
  private static final int PERCENT_SCALE = 2;
  private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

  private PurchaseInvoiceOcrVendorSimilarity() {
  }

  /**
   * The vendors whose whole normalized name is similar to a printed one (ETP-6361). The similarity is
   * PostgreSQL's {@code pg_trgm} {@code similarity()} (the one the product search uses) over BOTH names
   * in the normal form of {@link VendorNameNormalizer}, so a name that merely contains the text never
   * scores near 100. The stored names are normalized in SQL by the very expression the printed name is
   * normalized with in Java; the real-to-numeric cast drops the float noise (0.7 stays 0.7). Same row
   * scope as {@link PurchaseInvoiceOcrLookups#vendorsByTaxId}: active vendors of the session client in a readable organization.
   */
  private static final String SIMILAR_VENDORS_SQL = "SELECT s.id, s.name, s.sim FROM ("
      + "SELECT bp.c_bpartner_id AS id, bp.name AS name, CAST(similarity("
      + VendorNameNormalizer.sqlExpression("bp.name") + ", :term) AS numeric) * 100 AS sim"
      + " FROM c_bpartner bp WHERE bp.isvendor = 'Y' AND bp.isactive = 'Y'"
      + " AND bp.ad_client_id = :clientId AND bp.ad_org_id IN (:orgs)) s"
      + " WHERE s.sim >= :minPercent ORDER BY s.sim DESC, s.name ASC, s.id ASC LIMIT :limit";

  private static final String TRIGRAM_PROBE_SQL =
      "SELECT 1 FROM pg_extension WHERE extname = 'pg_trgm'";

  /** Whether {@code pg_trgm} is installed: {@code null} until it has been read once successfully. */
  private static volatile Boolean trigramInstalled;

  /**
   * Whether the {@code pg_trgm} extension is installed, read once and cached. A failed read is not
   * cached (it is retried next time) and answers {@code false}. Asking {@code similarity()} without
   * the extension would abort the processor's transaction, so the similarity search checks this first.
   */
  @SuppressWarnings("unchecked")
  static boolean trigramAvailable() {
    Boolean known = trigramInstalled;
    if (known != null) {
      return known;
    }
    try {
      boolean installed = !OBDal.getInstance().getSession().createNativeQuery(TRIGRAM_PROBE_SQL)
          .list().isEmpty();
      trigramInstalled = installed;
      return installed;
    } catch (RuntimeException e) {
      log.warn("OCR pg_trgm availability check failed: {}", e.getClass().getSimpleName());
      return false;
    }
  }

  /** Forgets the cached {@code pg_trgm} answer (tests). */
  static void resetTrigramCache() {
    trigramInstalled = null;
  }

  @SuppressWarnings("unchecked")
  static List<ScoredParty> similar(String name, int minPercent, int limit) {
    String term = VendorNameNormalizer.normalize(name);
    OBContext context = OBContext.getOBContext();
    if (term.isEmpty() || context == null || context.getReadableOrganizations().length == 0
        || !trigramAvailable()) {
      return List.of();
    }
    try {
      List<Object[]> rows = OBDal.getInstance().getSession().createNativeQuery(SIMILAR_VENDORS_SQL)
          .setParameter("term", term)
          .setParameter("clientId", context.getCurrentClient().getId())
          .setParameterList("orgs", java.util.Arrays.asList(context.getReadableOrganizations()))
          .setParameter("minPercent", BigDecimal.valueOf(minPercent))
          .setParameter("limit", limit)
          .list();
      List<ScoredParty> found = new ArrayList<>();
      for (Object[] row : rows) {
        BusinessPartner partner = OBDal.getInstance().get(BusinessPartner.class, (String) row[0]);
        if (TenantOwnership.isVisibleToCurrentTenant(partner)) {
          found.add(new ScoredParty(new Party((String) row[0], (String) row[1]),
              new BigDecimal(row[2].toString()).setScale(PERCENT_SCALE, RoundingMode.HALF_UP)
                  .min(HUNDRED)));
        }
      }
      return found;
    } catch (RuntimeException e) {
      log.warn("OCR vendor similarity lookup failed: {}", e.getClass().getSimpleName());
      return List.of();
    }
  }

  /** An active region the tenant can read, with the country it belongs to (ETP-6361). */
  static Optional<RegionRef> regionById(String id) {
    try {
      Region region = StringUtils.isBlank(id) ? null : OBDal.getInstance().get(Region.class, id);
      if (region == null || !Boolean.TRUE.equals(region.isActive())
          || region.getCountry() == null || !TenantOwnership.isVisibleToCurrentTenant(region)) {
        return Optional.empty();
      }
      return Optional.of(new RegionRef(region.getId(), region.getName(),
          region.getCountry().getId()));
    } catch (RuntimeException e) {
      log.warn("OCR region lookup by id failed: {}", e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  /** The ISO code and EU flag of the country {@link #countryIdByPrinted} resolves (ETP-6843 tax id key). */
  static Optional<OcrLookups.CountryFacts> countryFactsByPrinted(String printed) {
    try {
      List<InvoiceInboxConfirmSeeds.CountryRow> countries = InvoiceInboxLiveChecks.countries();
      String id = InvoiceInboxConfirmSeeds.countryId(printed, countries);
      String iso = InvoiceInboxConfirmSeeds.isoOf(id, countries);
      return iso == null ? Optional.empty()
          : Optional.of(new OcrLookups.CountryFacts(iso, InvoiceInboxLiveChecks.isEuCountry(id)));
    } catch (RuntimeException e) {
      log.warn("OCR country facts lookup failed: {}", e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  /**
   * The country a new vendor's address is created with: Spain when blank, else by ISO code, by name or
   * label, or by the explicit {@code id:<c_country_id>} marker (an active country; a bare id is no match).
   */
  static Optional<String> countryIdByPrinted(String printed) {
    try {
      return Optional.ofNullable(InvoiceInboxConfirmSeeds.countryId(printed,
          InvoiceInboxLiveChecks.countries()));
    } catch (RuntimeException e) {
      log.warn("OCR country lookup failed: {}", e.getClass().getSimpleName());
      return Optional.empty();
    }
  }
}
