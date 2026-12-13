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
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.erpCommon.utility.OBCurrencyUtils;
import org.openbravo.model.common.businesspartner.BusinessPartner;
import org.openbravo.model.common.businesspartner.Location;
import org.openbravo.model.common.currency.Currency;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.common.enterprise.OrganizationInformation;
import org.openbravo.model.common.geography.Region;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.model.common.plm.Product;
import org.openbravo.model.financialmgmt.tax.TaxRate;

import com.etendoerp.go.schemaforge.DefaultTaxResolver.Determination;
import com.etendoerp.go.schemaforge.DefaultTaxResolver.Result;
import com.etendoerp.go.schemaforge.data.SFSpec;
import com.etendoerp.go.schemaforge.ocr.OcrLookups;
import com.etendoerp.go.schemaforge.ocr.OcrUnitMatcher;
import com.etendoerp.go.schemaforge.ocr.TaxIdNormalizer;
import com.etendoerp.go.schemaforge.ocr.VendorNameNormalizer;
import com.etendoerp.go.schemaforge.util.NeoLanguage;
import com.etendoerp.go.schemaforge.util.NeoTrl;

/**
 * The lookups of the purchase-invoice OCR review (ETP-5715): what the application's review steps ask
 * the server when a supplier invoice is scanned, answered by the same code.
 *
 * <ul>
 *   <li><b>vendor and address</b> — the invoice header's own selectors ({@code C_BPartner_ID},
 *       {@code C_BPartner_Location_ID}), called with the context the form gives them;</li>
 *   <li><b>duplicates</b> — the invoices of the vendor with the same supplier number
 *       ({@code orderReference}), case-insensitively, not voided;</li>
 *   <li><b>products</b> — the similarity search the application's {@code /simsearch} runs, 3 candidates
 *       from 50 % up;</li>
 *   <li><b>taxes</b> — {@link PurchaseInvoiceLineHandler#resolveOwned}, the rule behind the lines'
 *       {@code defaultTax} action.</li>
 * </ul>
 *
 * <p>This class is the purchase-invoice customization of the review: what names purchase invoices
 * lives here and nowhere in the shared review ({@code ocr} package), which reaches it through the
 * {@code resolver} name of the OCR configuration ({@link OcrLookupsRegistry}). Every method is total:
 * a lookup that fails is logged (class name only, never document text) and answers "nothing found" or
 * "unknown".</p>
 */
public final class PurchaseInvoiceOcrLookups extends PurchaseInvoicePricingLookups {

  /** The name the OCR configuration uses to bind a document type to these lookups. */
  public static final String RESOLVER = "purchase-invoice";

  private static final String SYSTEM_CLIENT = "0";
  private static final Logger log = LogManager.getLogger(PurchaseInvoiceOcrLookups.class);

  private static final String SPEC = "purchase-invoice";
  private static final String HEADER = "header";
  private static final String COLUMN_VENDOR = "C_BPartner_ID";
  private static final String COLUMN_ADDRESS = "C_BPartner_Location_ID";
  private static final int DUPLICATE_LIMIT = 10;
  private static final String KEY_ID = "id";
  private static final String VOIDED = "VO";
  private static final int PERCENT_SCALE = 2;
  private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
  /**
   * The vendors whose whole normalized name is similar to a printed one (ETP-6361). The similarity is
   * PostgreSQL's {@code pg_trgm} {@code similarity()} (the one the product search uses) over BOTH names
   * in the normal form of {@link VendorNameNormalizer}, so a name that merely contains the text never
   * scores near 100. The stored names are normalized in SQL by the very expression the printed name is
   * normalized with in Java; the real-to-numeric cast drops the float noise (0.7 stays 0.7). Same row
   * scope as {@link #vendorsByTaxId}: active vendors of the session client in a readable organization.
   */
  private static final String SIMILAR_VENDORS_SQL = "SELECT s.id, s.name, s.sim FROM ("
      + "SELECT bp.c_bpartner_id AS id, bp.name AS name, CAST(similarity("
      + VendorNameNormalizer.sqlExpression("bp.name") + ", :term) AS numeric) * 100 AS sim"
      + " FROM c_bpartner bp WHERE bp.isvendor = 'Y' AND bp.isactive = 'Y'"
      + " AND bp.ad_client_id = :clientId AND bp.ad_org_id IN (:orgs)) s"
      + " WHERE s.sim >= :minPercent ORDER BY s.sim DESC, s.name ASC, s.id ASC LIMIT :limit";
  /** The translation entity of a tax: {@code C_Tax_Trl}, not the {@code <Base>Trl} convention. */
  private static final String TAX_TRL = "FinancialMgmtTaxTrl";

  /** What the invoice form hands the vendor selectors. */
  private static Map<String, String> vendorContext() {
    return new HashMap<>(Map.of("isSOTrx", "N", "isVendor", "Y"));
  }

  @Override
  public List<Party> searchVendors(String name, int limit) {
    List<Party> parties = new ArrayList<>();
    for (JSONObject item : selectorItems(COLUMN_VENDOR, name, limit, vendorContext())) {
      parties.add(new Party(item.optString(KEY_ID), OcrLookupRows.labelOf(item)));
    }
    return parties;
  }

  @Override
  public List<Party> vendorsByTaxId(String cleanTaxId, int limit) {
    Set<String> spellings = TaxIdNormalizer.variants(cleanTaxId);
    if (spellings.isEmpty()) {
      return List.of();
    }
    try {
      OBQuery<BusinessPartner> query = OBDal.getInstance().createQuery(BusinessPartner.class,
          "as bp where bp.vendor = true and bp.active = true and bp.client.id = :clientId"
              + " and upper(replace(replace(replace(replace(bp.taxID, '-', ''), ' ', ''),"
              + " '.', ''), '/', '')) in (:spellings) order by bp.name");
      query.setNamedParameter("clientId", OBContext.getOBContext().getCurrentClient().getId());
      query.setNamedParameter("spellings", spellings);
      query.setMaxResult(limit);
      List<Party> parties = new ArrayList<>();
      for (BusinessPartner partner : query.list()) {
        if (TenantOwnership.isVisibleToCurrentTenant(partner)) {
          parties.add(new Party(partner.getId(), partner.getName()));
        }
      }
      return parties;
    } catch (RuntimeException e) {
      log.warn("OCR vendor lookup by tax id failed: {}", e.getClass().getSimpleName());
      return List.of();
    }
  }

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

  @Override
  @SuppressWarnings("unchecked")
  public List<ScoredParty> similarVendors(String name, int minPercent, int limit) {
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

  @Override
  public String vendorTaxId(String vendorId) {
    try {
      BusinessPartner partner = TenantOwnership.loadOwned(BusinessPartner.class, vendorId);
      return partner == null ? "" : StringUtils.trimToEmpty(partner.getTaxID());
    } catch (RuntimeException e) {
      log.warn("OCR vendor tax id read failed: {}", e.getClass().getSimpleName());
      return "";
    }
  }

  @Override
  public Optional<Party> vendorById(String id) {
    try {
      BusinessPartner partner = StringUtils.isBlank(id) ? null
          : OBDal.getInstance().get(BusinessPartner.class, id);
      if (partner == null || !Boolean.TRUE.equals(partner.isVendor())
          || !Boolean.TRUE.equals(partner.isActive())
          || !TenantOwnership.isVisibleToCurrentTenant(partner)) {
        return Optional.empty();
      }
      return Optional.of(new Party(partner.getId(), partner.getName()));
    } catch (RuntimeException e) {
      log.warn("OCR vendor lookup by id failed: {}", e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  /** An active region the tenant can read, with the country it belongs to (ETP-6361). */
  @Override
  public Optional<RegionRef> regionById(String id) {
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

  /** The country a new vendor's address is created with: Spain when blank, else by ISO code or name. */
  @Override
  public Optional<String> countryIdByPrinted(String printed) {
    try {
      return Optional.ofNullable(InvoiceInboxConfirmSeeds.countryId(printed,
          InvoiceInboxLiveChecks.countries()));
    } catch (RuntimeException e) {
      log.warn("OCR country lookup failed: {}", e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  @Override
  public Optional<Party> productById(String id) {
    try {
      Product product = StringUtils.isBlank(id) ? null : OBDal.getInstance().get(Product.class, id);
      if (product == null || !Boolean.TRUE.equals(product.isActive())
          || !TenantOwnership.isVisibleToCurrentTenant(product)) {
        return Optional.empty();
      }
      return Optional.of(new Party(product.getId(), product.getName()));
    } catch (RuntimeException e) {
      log.warn("OCR product lookup by id failed: {}", e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  @Override
  public Optional<Party> productCategoryById(String id) {
    return translatedById(org.openbravo.model.common.plm.ProductCategory.class, "ProductCategory",
        id);
  }

  @Override
  public Optional<Party> uomById(String id) {
    return translatedById(org.openbravo.model.common.uom.UOM.class, "UOM", id);
  }

  /**
   * The unit a line printed, among the active units the tenant can see ({@link OcrUnitMatcher}).
   * The table is small and a document asks once per distinct printed text, so the rows are read
   * per call rather than cached in an instance that outlives a request.
   */
  @Override
  public Optional<Party> uomByPrintedUnit(String printed) {
    return PurchaseInvoiceProductDefaults.unitIdByPrintedUnit(printed).flatMap(this::uomById);
  }

  /** The default unit of the product window: {@link ProductDefaultsHandler#resolveDefaultId}. */
  @Override
  public Optional<Party> defaultUom() {
    return PurchaseInvoiceProductDefaults.defaultUnitId().flatMap(this::uomById);
  }

  /**
   * The rule of the AD default of {@code M_Product.M_Product_Category_ID}: see
   * {@link PurchaseInvoiceProductDefaults#defaultCategoryId}.
   */
  @Override
  public Optional<Party> defaultProductCategory(String organizationId) {
    return PurchaseInvoiceProductDefaults.defaultCategoryId(organizationId)
        .flatMap(this::productCategoryById);
  }

  /** An active row of the tenant by id, named in the session language (falling back to the base name). */
  private static <T extends org.openbravo.base.structure.BaseOBObject
      & org.openbravo.base.structure.ActiveEnabled> Optional<Party> translatedById(
      Class<T> type, String entityName, String id) {
    try {
      T row = StringUtils.isBlank(id) ? null : OBDal.getInstance().get(type, id);
      if (row == null || !Boolean.TRUE.equals(row.isActive())
          || !TenantOwnership.isVisibleToCurrentTenant(row)) {
        return Optional.empty();
      }
      String base = String.valueOf(row.get("name"));
      String name = NeoTrl.translatedNames(entityName, List.of(id), NeoLanguage.currentCode())
          .getOrDefault(id, base);
      return Optional.of(new Party(id, name));
    } catch (RuntimeException e) {
      log.warn("OCR {} lookup by id failed: {}", entityName, e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  /**
   * The rule of the invoice line's {@code C_Tax_ID} validation ({@code C_Tax_IsSOTrx_Date}) for a
   * purchase: valid from the document date, purchase or both, client or System. The DAL query adds
   * the role's readable clients and organizations.
   */
  @Override
  public Optional<Tax> taxById(String id, String invoiceDate) {
    try {
      if (StringUtils.isBlank(id)) {
        return Optional.empty();
      }
      OBQuery<TaxRate> query = OBDal.getInstance().createQuery(TaxRate.class,
          "as t where t.id = :id and t.active = true and t.validFromDate <= :date"
              + " and t.salesPurchaseType in ('P', 'B') and t.client.id in (:clients)");
      query.setNamedParameter("id", id);
      query.setNamedParameter("date", dateOf(invoiceDate));
      query.setNamedParameter("clients",
          List.of(OBContext.getOBContext().getCurrentClient().getId(), "0"));
      query.setMaxResult(1);
      TaxRate tax = query.uniqueResult();
      if (tax == null || !TenantOwnership.isVisibleToCurrentTenant(tax)) {
        return Optional.empty();
      }
      String name = NeoTrl.translatedNames("FinancialMgmtTaxRate", TAX_TRL, List.of(id),
          NeoLanguage.currentCode()).getOrDefault(id, StringUtils.defaultString(tax.getName()));
      return Optional.of(new Tax(tax.getId(), name, tax.getRate()));
    } catch (RuntimeException e) {
      log.warn("OCR tax lookup by id failed: {}", e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  @Override
  public Map<String, String> taxDocAmountModes(Collection<String> taxIds) {
    Collection<String> ids = OcrLookupRows.distinctIds(taxIds);
    Map<String, String> out = new HashMap<>();
    if (ids.isEmpty()) {
      return out;
    }
    try {
      OBQuery<TaxRate> query = OBDal.getInstance().createQuery(TaxRate.class,
          "as t where t.id in (:ids)");
      query.setNamedParameter("ids", ids);
      // Display and rounding mode of a tax already on the document: no validity rule, and an
      // inactive tax keeps its name. The tenant fence below stays.
      query.setFilterOnActive(false);
      for (TaxRate tax : query.list()) {
        if (TenantOwnership.isVisibleToCurrentTenant(tax)) {
          out.put(tax.getId(), "L".equals(tax.getDocTaxAmount()) ? "L" : "D");
        }
      }
    } catch (RuntimeException e) {
      log.warn("OCR tax rounding mode lookup failed: {}", e.getClass().getSimpleName());
    }
    return out;
  }

  /**
   * The default currency of a new purchase invoice: the organization's, else the client's (the AD
   * default {@code @C_Currency_ID@} of {@code C_Invoice}). The vendor and its price list infer
   * NOTHING: in Etendo GO a price list's own currency is a Classic leftover (a list only dictates a
   * price in the organization currency) and the invoice header never moves its currency on a
   * business-partner or price-list change (ETP-4029, {@code blockCalloutCurrencyUpdate}); the user
   * changes it directly. {@code vendorId} is kept for the interface and ignored. The scale is {@link NeoCurrencyPrecision}, the one every document line of GO rounds to.
   */
  @Override
  public Optional<DocCurrency> documentCurrency(String vendorId) {
    return documentCurrency(vendorId, null);
  }

  /**
   * As {@link #documentCurrency(String)}; the organization is the one of the document
   * ({@code organizationId}, tenant-checked), the session's when it is {@code null} or not visible.
   */
  @Override
  public Optional<DocCurrency> documentCurrency(String vendorId, String organizationId) {
    try {
      OBContext context = OBContext.getOBContext();
      Organization organization = documentOrganization(organizationId, context);
      Currency currency = organization == null ? null : organization.getCurrency();
      if (currency == null && context.getCurrentClient() != null) {
        currency = context.getCurrentClient().getCurrency();
      }
      return Optional.ofNullable(currency).map(PurchaseInvoiceOcrLookups::describe);
    } catch (RuntimeException e) {
      log.warn("OCR document currency lookup failed: {}", e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  /** The document's organization when given and visible to the tenant, else the session's. */
  private static Organization documentOrganization(String organizationId, OBContext context) {
    if (!StringUtils.isBlank(organizationId)) {
      Organization organization = OBDal.getInstance().get(Organization.class, organizationId);
      if (organization != null && TenantOwnership.isVisibleToCurrentTenant(organization)) {
        return organization;
      }
    }
    return context.getCurrentOrganization();
  }

  /**
   * A currency by id, with its scale. A currency belongs to the System client or to a tenant, so it
   * must be visible to the current tenant ({@link TenantOwnership#isVisibleToCurrentTenant}); the id
   * only ever comes from the server-stored {@code header.currencyId}, never from a request.
   */
  @Override
  public Optional<DocCurrency> currencyById(String currencyId) {
    try {
      Currency currency = StringUtils.isBlank(currencyId) ? null
          : OBDal.getInstance().get(Currency.class, currencyId);
      return Optional.ofNullable(currency).filter(TenantOwnership::isVisibleToCurrentTenant)
          .map(PurchaseInvoiceOcrLookups::describe);
    } catch (RuntimeException e) {
      log.warn("OCR currency lookup failed: {}", e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  /**
   * The active currency with this ISO code, among those of the current client and of System
   * ({@code 0}) only: in admin mode the DAL filter can be wider than the tenant, so the clients are
   * named in the query and each row is checked with {@link TenantOwnership}. When both the tenant
   * and System define the code, the tenant's own wins, then the lowest id: deterministic.
   */
  @Override
  public Optional<DocCurrency> currencyByCode(String isoCode) {
    if (StringUtils.isBlank(isoCode)) {
      return Optional.empty();
    }
    try {
      String ownClient = OBContext.getOBContext().getCurrentClient().getId();
      OBQuery<Currency> query = OBDal.getInstance().createQuery(Currency.class,
          "as c where c.iSOCode = :iso and c.active = true and c.client.id in (:clients)");
      query.setNamedParameter("iso", isoCode);
      query.setNamedParameter("clients", List.of(ownClient, SYSTEM_CLIENT));
      return query.list().stream().filter(TenantOwnership::isVisibleToCurrentTenant)
          .min(java.util.Comparator
              .comparingInt((Currency c) -> ownClient.equals(c.getClient().getId()) ? 0 : 1)
              .thenComparing(Currency::getId))
          .map(PurchaseInvoiceOcrLookups::describe);
    } catch (RuntimeException e) {
      log.warn("OCR currency by code lookup failed: {}", e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  /**
   * The active currencies whose symbol is {@code symbol}, among the ones the invoice currency
   * selector offers ({@link CurrencyOptionsHandler#selectableCurrencies}) plus the organization's
   * own currency.
   */
  @Override
  public List<DocCurrency> currenciesBySymbol(String symbol, String organizationId) {
    if (StringUtils.isBlank(symbol)) {
      return List.of();
    }
    try {
      OBContext context = OBContext.getOBContext();
      Organization organization = documentOrganization(organizationId, context);
      String orgId = organization == null ? null : organization.getId();
      String orgCurrencyId = orgId == null ? null : OBCurrencyUtils.getOrgCurrency(orgId);
      if (orgCurrencyId == null) {
        return List.of();
      }
      String clientId = organization.getClient().getId();
      Map<String, String> offered = new java.util.LinkedHashMap<>();
      offered.put(orgCurrencyId, null);
      offered.putAll(CurrencyOptionsHandler.selectableCurrencies(
          OBDal.getInstance().getConnection(), orgCurrencyId, clientId, orgId));
      List<DocCurrency> out = new ArrayList<>();
      for (String currencyId : offered.keySet()) {
        Currency currency = OBDal.getInstance().get(Currency.class, currencyId);
        if (currency != null && Boolean.TRUE.equals(currency.isActive())
            && TenantOwnership.isVisibleToCurrentTenant(currency)
            && symbol.equals(currency.getSymbol())) {
          out.add(describe(currency));
        }
      }
      return out;
    } catch (java.sql.SQLException | RuntimeException e) {
      log.warn("OCR currency by symbol lookup failed: {}", e.getClass().getSimpleName());
      return List.of();
    }
  }

  private static DocCurrency describe(Currency currency) {
    return new DocCurrency(currency.getId(), currency.getISOCode(), currency.getSymbol(),
        NeoCurrencyPrecision.forCurrencyId(currency.getId()).getAsInt());
  }

  @Override
  public Map<String, String> taxNames(Collection<String> taxIds) {
    Collection<String> ids = OcrLookupRows.distinctIds(taxIds);
    Map<String, String> out = new HashMap<>();
    if (ids.isEmpty()) {
      return out;
    }
    try {
      OBQuery<TaxRate> query = OBDal.getInstance().createQuery(TaxRate.class,
          "as t where t.id in (:ids)");
      query.setNamedParameter("ids", ids);
      // Display and rounding mode of a tax already on the document: no validity rule, and an
      // inactive tax keeps its name. The tenant fence below stays.
      query.setFilterOnActive(false);
      Map<String, String> translated = NeoTrl.translatedNames("FinancialMgmtTaxRate", TAX_TRL, ids,
          NeoLanguage.currentCode());
      for (TaxRate tax : query.list()) {
        if (TenantOwnership.isVisibleToCurrentTenant(tax)) {
          out.put(tax.getId(), translated.getOrDefault(tax.getId(),
              StringUtils.defaultString(tax.getName())));
        }
      }
    } catch (RuntimeException e) {
      log.warn("OCR tax names lookup failed: {}", e.getClass().getSimpleName());
    }
    return out;
  }

  @Override
  public Map<String, VendorDetails> vendorDetails(Collection<String> vendorIds) {
    Collection<String> ids = OcrLookupRows.distinctIds(vendorIds);
    Map<String, VendorDetails> out = new HashMap<>();
    if (ids.isEmpty()) {
      return out;
    }
    try {
      OBQuery<BusinessPartner> query = OBDal.getInstance().createQuery(BusinessPartner.class,
          "as bp where bp.id in (:ids)");
      query.setNamedParameter("ids", ids);
      List<BusinessPartner> visible = new ArrayList<>();
      for (BusinessPartner partner : query.list()) {
        if (TenantOwnership.isVisibleToCurrentTenant(partner)) {
          visible.add(partner);
        }
      }
      Map<String, String> cities = firstCities(visible);
      for (BusinessPartner partner : visible) {
        out.put(partner.getId(), new VendorDetails(StringUtils.defaultString(partner.getName()),
            StringUtils.trimToEmpty(partner.getTaxID()), cities.getOrDefault(partner.getId(), "")));
      }
    } catch (RuntimeException e) {
      log.warn("OCR vendor details lookup failed: {}", e.getClass().getSimpleName());
    }
    return out;
  }

  /**
   * The city of each partner's first (oldest) active address, one query for all of them. A failure
   * only costs the cities: the caller keeps name and tax id. Also used by the vendor selector's
   * tax id and city (ETP-6361, {@code VendorSelectorDetailsPolicy}).
   *
   * @param partners the business partners whose city is wanted
   * @return the city by partner id; a partner with no active address maps to nothing, and the map is
   *         empty when there are no partners or the lookup failed
   */
  public static Map<String, String> firstCities(List<BusinessPartner> partners) {
    Map<String, String> cities = new HashMap<>();
    if (partners.isEmpty()) {
      return cities;
    }
    try {
      List<String> ids = new ArrayList<>();
      for (BusinessPartner partner : partners) {
        ids.add(partner.getId());
      }
      OBQuery<Location> query = OBDal.getInstance().createQuery(Location.class,
          "as l where l.businessPartner.id in (:ids) and l.active = true"
              + " order by l.creationDate, l.id");
      query.setNamedParameter("ids", ids);
      for (Location location : query.list()) {
        String partnerId = location.getBusinessPartner().getId();
        if (!cities.containsKey(partnerId)) {
          cities.put(partnerId, location.getLocationAddress() == null ? ""
              : StringUtils.trimToEmpty(location.getLocationAddress().getCityName()));
        }
      }
    } catch (RuntimeException e) {
      log.warn("OCR vendor city lookup failed: {}", e.getClass().getSimpleName());
    }
    return cities;
  }

  @Override
  public Map<String, ProductDetails> productDetails(Collection<String> productIds) {
    Collection<String> ids = OcrLookupRows.distinctIds(productIds);
    Map<String, ProductDetails> out = new HashMap<>();
    if (ids.isEmpty()) {
      return out;
    }
    try {
      OBQuery<Product> query = OBDal.getInstance().createQuery(Product.class,
          "as p where p.id in (:ids)");
      query.setNamedParameter("ids", ids);
      List<Product> visible = new ArrayList<>();
      for (Product product : query.list()) {
        if (TenantOwnership.isVisibleToCurrentTenant(product)) {
          visible.add(product);
        }
      }
      // Names follow the session language like the selectors do (NeoTrl, the *_Trl rows), and fall
      // back to the base name. BusinessPartner has no translation table.
      String language = NeoLanguage.currentCode();
      Map<String, String> productNames = NeoTrl.translatedNames("Product", ids, language);
      Map<String, String> categoryNames = NeoTrl.translatedNames("ProductCategory",
          OcrLookupRows.idsOf(visible, true), language);
      Map<String, String> uomNames = NeoTrl.translatedNames("UOM", OcrLookupRows.idsOf(visible, false),
          language);
      for (Product product : visible) {
        String category = product.getProductCategory() == null ? ""
            : categoryNames.getOrDefault(product.getProductCategory().getId(),
                StringUtils.defaultString(product.getProductCategory().getName()));
        String uom = product.getUOM() == null ? ""
            : uomNames.getOrDefault(product.getUOM().getId(),
                StringUtils.defaultString(product.getUOM().getName()));
        out.put(product.getId(), new ProductDetails(productNames.getOrDefault(product.getId(),
            StringUtils.defaultString(product.getName())),
            StringUtils.defaultString(product.getSearchKey()), category, uom));
      }
    } catch (RuntimeException e) {
      log.warn("OCR product details lookup failed: {}", e.getClass().getSimpleName());
    }
    return out;
  }

  @Override
  public Address vendorAddress(String vendorId) {
    Map<String, String> context = vendorContext();
    context.put(COLUMN_VENDOR, vendorId);
    NeoResponse response = selector(COLUMN_ADDRESS, null, 1, context);
    if (response == null) {
      return new Address(AddressState.UNKNOWN, null);
    }
    JSONArray items = response.getBody() == null ? null : response.getBody().optJSONArray("items");
    if (items == null) {
      return new Address(AddressState.UNKNOWN, null);
    }
    JSONObject first = items.optJSONObject(0);
    return first == null || StringUtils.isBlank(first.optString(KEY_ID, ""))
        ? new Address(AddressState.MISSING, null)
        : new Address(AddressState.PRESENT, first.optString(KEY_ID));
  }

  @Override
  public Duplicates duplicates(String vendorId, String documentNo) {
    String wanted = StringUtils.trimToEmpty(documentNo);
    if (vendorId == null || wanted.isEmpty()) {
      return new Duplicates(false, List.of());
    }
    try {
      OBQuery<Invoice> query = OBDal.getInstance().createQuery(Invoice.class,
          "as i where i.salesTransaction = false and i.businessPartner.id = :vendorId"
              + " and upper(trim(i.orderReference)) = :reference"
              + " and i.documentStatus <> :voided");
      query.setNamedParameter("vendorId", vendorId);
      query.setNamedParameter("reference", wanted.toUpperCase(Locale.ROOT));
      query.setNamedParameter("voided", VOIDED);
      query.setMaxResult(DUPLICATE_LIMIT);
      List<Duplicate> found = new ArrayList<>();
      for (Invoice invoice : query.list()) {
        found.add(new Duplicate(invoice.getId(), invoice.getDocumentNo()));
      }
      return new Duplicates(true, found);
    } catch (RuntimeException e) {
      log.warn("OCR duplicate lookup failed: {}", e.getClass().getSimpleName());
      return new Duplicates(false, List.of());
    }
  }

  @Override
  public List<List<Candidate>> productCandidates(List<String> descriptions) {
    return productCandidates(descriptions, PurchaseInvoiceOcrProductSearch.DEFAULT_CANDIDATES);
  }

  @Override
  public List<List<Candidate>> productCandidates(List<String> descriptions, int limit) {
    List<List<Candidate>> out = new ArrayList<>();
    for (String description : descriptions) {
      out.add(PurchaseInvoiceOcrProductSearch.search(description, limit));
    }
    return out;
  }

  @Override
  public Optional<List<List<HistoryProduct>>> productHistory(String vendorId,
      List<String> descriptions) {
    return PurchaseInvoiceProductHistory.find(vendorId, descriptions);
  }

  @Override
  public TaxAnswer defaultTax(String locationId, String invoiceDate, BigDecimal rate) {
    try {
      Result result = PurchaseInvoiceLineHandler.resolveOwned(locationId, null, dateOf(invoiceDate),
          rate);
      if (result == null) {
        return new TaxAnswer(false, null, List.of());
      }
      List<Tax> candidates = new ArrayList<>();
      for (Determination candidate : result.candidates()) {
        candidates.add(tax(candidate));
      }
      return new TaxAnswer(true, result.chosen() == null ? null : tax(result.chosen()), candidates);
    } catch (RuntimeException e) {
      log.warn("OCR default tax lookup failed: {}", e.getClass().getSimpleName());
      return new TaxAnswer(false, null, List.of());
    }
  }

  private static Tax tax(Determination determination) {
    return new Tax(determination.taxId(), determination.taxName(), determination.rate());
  }

  /** Start of day in the server timezone, as {@code defaultTax} reads {@code invoiceDate}; today when blank. */
  private static Date dateOf(String isoDate) {
    if (StringUtils.isBlank(isoDate)) {
      return new Date();
    }
    try {
      return Date.from(LocalDate.parse(isoDate.trim()).atStartOfDay(ZoneId.systemDefault())
          .toInstant());
    } catch (DateTimeParseException e) {
      return new Date();
    }
  }

  @Override
  public String organizationTaxId() {
    try {
      String orgId = OBContext.getOBContext().getCurrentOrganization().getId();
      OrganizationInformation info = OBDal.getInstance().get(OrganizationInformation.class,
          orgId);
      return info == null ? null : info.getTaxID();
    } catch (RuntimeException e) {
      log.warn("OCR organization tax id lookup failed: {}", e.getClass().getSimpleName());
      return null;
    }
  }

  private static List<JSONObject> selectorItems(String column, String search, int limit,
      Map<String, String> context) {
    List<JSONObject> out = new ArrayList<>();
    NeoResponse response = selector(column, search, limit, context);
    JSONArray items = response == null || response.getBody() == null ? null
        : response.getBody().optJSONArray("items");
    for (int i = 0; items != null && i < items.length(); i++) {
      JSONObject item = items.optJSONObject(i);
      if (item != null && !StringUtils.isBlank(item.optString(KEY_ID, ""))) {
        out.add(item);
      }
    }
    return out;
  }

  /**
   * The invoice header's own selector, or {@code null} when it cannot be asked or answers a failure.
   * Every failure is logged with its kind only (spec missing, HTTP status, exception class): never
   * document text, names or ids.
   */
  private static NeoResponse selector(String column, String search, int limit,
      Map<String, String> context) {
    try {
      SFSpec spec = NeoServletSupport.findSpec(SPEC);
      if (spec == null) {
        log.warn("OCR selector {} not asked: spec {} not found", column, SPEC);
        return null;
      }
      NeoResponse response = NeoSelectorService.querySelector(spec.getId(), HEADER, column, search,
          limit, 0, context);
      if (response.getHttpStatus() >= 400) {
        log.warn("OCR selector {} answered HTTP {}", column, response.getHttpStatus());
        return null;
      }
      return response;
    } catch (RuntimeException e) {
      log.warn("OCR selector {} lookup failed: {}", column, e.getClass().getSimpleName());
      return null;
    }
  }
}
