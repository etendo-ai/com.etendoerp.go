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
 * All portions are Copyright © 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import java.io.IOException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.LockMode;
import org.hibernate.LockOptions;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.client.kernel.RequestContext;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.common.enterprise.OrganizationInformation;
import org.openbravo.model.financialmgmt.payment.FIN_FinancialAccount;
import org.openbravo.module.remittance.Remittance;
import org.openbravo.module.remittance.RemittanceType;

import com.etendoerp.go.common.MalformedJsonException;
import com.etendoerp.go.schemaforge.data.SFSpec;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.go.schemaforge.util.NeoActionContract;

/**
 * ETP-6148 — customization of the {@code remittance} spec's header ({@code REM_Remittance}, the
 * Classic «Remittance» window).
 *
 * <ul>
 *   <li><b>Flag.</b> With {@code sepa-remittances} off every request (CRUD, defaults, selectors,
 *       callouts) answers 403 {@code feature_disabled}.</li>
 *   <li><b>Remittance account</b> ({@link #accountRefusal}): a Bank account
 *       ({@value #MSG_ACCOUNT_NOT_BANK}) in euros ({@value #MSG_ACCOUNT_NOT_EUR}, ETP-6247,
 *       {@link RemittanceSepaProvisioning#isEurAccount}) with a valid IBAN for its country
 *       ({@value #MSG_ACCOUNT_IBAN_REQUIRED}, the same pair check as the account form,
 *       {@link FinancialAccountCountrySupport#validateIbanCountryPair}) that has the remittance
 *       payment methods linked ({@value #MSG_ACCOUNT_NOT_ALLOWED}). A Bank account gets those links
 *       when it is created with the {@code sepa-remittances} flag on
 *       ({@link FinancialAccountRemittanceSupport}). An older one, created before the flag or with
 *       it off (a <i>never-linked</i> Bank account, CP-16 of ETP-6148), is offered by both
 *       selectors (pure reads) and gets the methods on the first header write that names it
 *       ({@link #provisionIfNeverLinked}, before any entity of the write is loaded); if that fails
 *       the write answers {@value #MSG_ACCOUNT_NOT_ALLOWED}. Flag-gated (the whole header is).
 *       EUR only: an account in another currency is never offered, never provisioned, and refused
 *       with {@value #MSG_ACCOUNT_NOT_EUR} by every write that sets the account or type, by
 *       {@code prepareRemittanceAccount} / {@code sepaFileData}, and by {@code process} /
 *       {@code confirm}. An account whose links were
 *       deactivated when it left Bank is not re-provisioned.</li>
 *   <li><b>Defaults</b> (ETP-6516) prefill no account, no type and no name: the user picks the
 *       account and the type, and the name is only suggested as a placeholder
 *       ({@code name$_placeholder}); a name left empty is filled on create ({@link #afterHandle}).</li>
 *   <li><b>Writes.</b> The account must be a remittance account (above, 422) and the type must be a
 *       provisioned remittance type whose payment method is actively linked to that account
 *       ({@code ETGO_RemittanceTypeNotAvailable}); a processed remittance cannot be
 *       modified or deleted ({@code ETGO_RemittanceProcessedNotEditable}); the name is required and
 *       at most {@value #NAME_MAX_LENGTH} characters. All 422 except the name checks (400). The
 *       document type ({@code REM_REM}) and the date come from their AD defaults, injected by the
 *       generic create.</li>
 *   <li><b>Selectors</b>, served here rather than through a {@code SelectorContextPolicy}, which
 *       would leak into every financial-account selector of the instance: {@code financialAccount}
 *       offers the Bank accounts in euros with the remittance payment methods, with or without a
 *       valid IBAN, each item marked {@code ibanValid} / {@code iban} ({@link #eligibilityRefusal});
 *       {@code remittanceType} only the provisioned types linked to the account the form already holds (request parameter
 *       {@value #PARAM_ACCOUNT}, the field's {@code dependsOn.filterKey}). No account, or an
 *       account not in euros, no types.</li>
 *   <li><b>Callouts</b> are answered here and never reach Classic's. The header's only callout,
 *       {@code REM_RemittanceType_FinAccount} on the type, rebuilds the account combo from the
 *       type (the reverse of this window's order, where the type depends on the account) and sets
 *       {@code isdiscount}, which the spec does not expose; and it dereferences the type without a
 *       null check, so clearing the type — which the dependent field does whenever the account
 *       changes — fails inside the callout. {@link #protectedCreateCalloutFields} keeps the create
 *       cascade from touching the account for the same reason. The one answer given is the
 *       <b>name suggestion</b> ({@link RemittanceNameSuggestion}): a change of {@code dueDate} or
 *       {@code remittanceType} on a NEW remittance answers
 *       {@code updates["name$_placeholder"] = {value}} — «Cobros noviembre 2026» — a PLACEHOLDER
 *       the SPA shows in the empty name field and never saves (ETP-6516; the name value is never
 *       touched, so a typed name is never overwritten); an existing remittance (the form carries
 *       an {@code id}) never gets one. Every other callout is answered empty.</li>
 *   <li><b>«Datos para el fichero SEPA»</b>: declared read action {@code sepaFileData}
 *       ({@link RemittanceSepaFileData}, {@link RemittanceSepaFileDataAction}) — the account's IBAN and the
 *       computed creditor identifier, for a saved or a new remittance. The IBAN the user types
 *       there is saved on the account by the SPA through the financial-account spec, never
 *       here.</li>
 *   <li><b>«Seleccionar desde factura»</b>: declared actions {@code availableDueItems} and
 *       {@code selectDueItems}, {@code syncDueItems} ({@link RemittanceDueItems}); 422 on a
 *       processed remittance. <b>«Actualizar línea»</b> (ETP-6516): {@code refreshLine}
 *       ({@link RemittanceLineRefresh}) re-links a line whose detail received a payment to the
 *       free part of its due.</li>
 *   <li><b>«Procesar»</b>: declared action {@code process} ({@link RemittanceProcessAction}),
 *       Classic's {@code REMRemittanceProcess}; 422 when already processed, without lines, or
 *       refused by REM. <b>«Reactivar»</b>: {@code reactivate}, the same process with action
 *       {@code R}; 422 when not processed, collected/paid/voided, or refused by REM.</li>
 *   <li><b>«Confirmar», «Enviada al banco», «Cobrada»</b> (ETP-6247): {@code confirm} processes the
 *       remittance WITHOUT the automatic settlement (payments Remitted, invoices unpaid, status
 *       {@code PR}) and stores its SEPA file; {@code markSent} ({@code PR -> SB},
 *       informational), its undo {@code markPendingSend} ({@code SB -> PR}) and
 *       {@code markCollected} (settles every payment on the due date, {@code CT}/{@code PT}) are
 *       {@link RemittanceStatusAction}. A remittance created through GO keeps
 *       {@code EM_Etar_Automaticprocess = N} until collected.</li>
 *   <li><b>«Preparar cuenta»</b> (CP-16 of ETP-6148): declared write action
 *       {@code prepareRemittanceAccount} ({@link RemittanceAccountPreparation}) sets up a
 *       never-linked Bank account before the remittance is saved, so the type selector has types
 *       to offer.</li>
 *   <li><b>Due date</b>: a new or changed {@code dueDate} earlier than today (server calendar day,
 *       JVM default time zone) is refused with 422 {@value #MSG_DUE_DATE_PAST}; an unchanged past
 *       date of an existing remittance is accepted ({@link RemittanceHeaderWrites}).</li>
 *   <li><b>Create without a name</b> (REST, and MCP through {@link #resolveServerCreateFields}):
 *       when the body has a {@code dueDate} and no name, the suggestion is used. A name the caller
 *       sends always wins; updates are never touched.</li>
 * </ul>
 *
 * <p>The handler keeps the hooks and the DAL seams; the account rules and their seams live in its
 * base class {@link RemittanceAccountRules}, and the work is split by responsibility into
 * {@link RemittanceHeaderWrites} (writes), {@link RemittanceHeaderSelectors} (selectors),
 * {@link RemittanceNameCallout} (callouts and the suggested name),
 * {@link RemittanceSepaFileDataAction} ({@code sepaFileData}), {@link RemittanceHeaderActions}
 * (the action dispatch and the due-items actions) and {@link RemittanceRequestParams}
 * (the query string of an action). Each reads the DAL, the request and the day through the
 * handler's package-private seams, so a test stubs them on the handler as before.
 */
@NeoExtension(spec = "remittance", entity = "remittance")
public class RemittanceHeaderHandler extends RemittanceAccountRules implements NeoHandler {

  private static final Logger log = LogManager.getLogger(RemittanceHeaderHandler.class);

  static final String FIELD_ACCOUNT = "financialAccount";
  static final String FIELD_TYPE = "remittanceType";
  static final String FIELD_NAME = "name";
  /** ETP-6247: the remittance's own IBAN ({@code REM_REMITTANCE.IBAN}, DAL {@code iBAN}). */
  static final String FIELD_IBAN = RemittanceIban.PROPERTY;
  /** ETP-6247: the direct debit scheme of a collection remittance. */
  static final String FIELD_SCHEME = RemittanceSepaOptions.PROPERTY_SCHEME;
  /** ETP-6247: the remittance's own SEPA creditor identifier (DAL {@code creditorIdentifier}). */
  static final String FIELD_CREDITOR_ID = RemittanceCreditorId.REMITTANCE_PROPERTY;
  static final String MSG_SCHEME_INVALID = "ETGO_RemittanceSchemeInvalid";
  static final String MSG_OPTIONS_COLLECTION_ONLY = "ETGO_RemittanceOptionsCollectionOnly";
  /** ETP-6247: the IBAN written on the remittance is not a valid IBAN. */
  static final String MSG_IBAN_INVALID = "ETGO_RemittanceIbanInvalid";
  static final String FIELD_DUE_DATE = "dueDate";
  static final String COLUMN_DUE_DATE = "Duedate";
  static final String COLUMN_TYPE_FOR_CALLOUT = "REM_Remittance_Type_ID";
  static final String COLUMN_ACCOUNT = "FIN_Financial_Account_ID";
  static final String COLUMN_TYPE = "REM_Remittance_Type_ID";
  /** Request parameter the type selector reads the chosen account from. */
  static final String PARAM_ACCOUNT = "FIN_Financial_Account_ID";
  static final int NAME_MAX_LENGTH = 60;

  /** A Bank account with a valid IBAN but without the remittance payment methods. */
  static final String MSG_ACCOUNT_NOT_ALLOWED = "ETGO_RemittanceAccountNotAllowed";
  /**
   * ETP-6516: a create without the account / without the type (422). Catalog-only
   * ({@code neo_hints}), no {@code AD_MESSAGE} row.
   */
  static final String MSG_ACCOUNT_REQUIRED = "ETGO_RemittanceAccountRequired";
  static final String MSG_TYPE_REQUIRED = "ETGO_RemittanceTypeRequired";
  static final String MSG_ACCOUNT_NOT_BANK ="ETGO_RemittanceAccountNotBank";
  static final String MSG_ACCOUNT_IBAN_REQUIRED = "ETGO_RemittanceAccountIbanRequired";
  /**
   * ETP-6247: the account is not in euros, the only currency of a SEPA remittance account.
   * Catalog-only ({@code neo_hints}), no {@code AD_MESSAGE} row.
   */
  static final String MSG_ACCOUNT_NOT_EUR = "ETGO_RemittanceAccountNotEur";
  /** {@code FIN_FINANCIAL_ACCOUNT.TYPE} of a bank account. */
  static final String TYPE_BANK = "B";
  static final String MSG_TYPE_NOT_AVAILABLE = "ETGO_RemittanceTypeNotAvailable";
  static final String MSG_PROCESSED = "ETGO_RemittanceProcessedNotEditable";
  /** The body key the SPA process dialog posts its collected parameters under. */
  static final String FIELD_VALUES = "fieldValues";
  static final String MSG_NAME_REQUIRED = "ETGO_RemittanceNameRequired";
  static final String MSG_NAME_TOO_LONG = "ETGO_RemittanceNameTooLong";
  /** Catalog-only ({@code neo_hints}), no {@code AD_MESSAGE} row. */
  static final String MSG_DUE_DATE_PAST = "ETGO_RemittanceDueDatePast";

  /** The record id the SPA sends for a remittance that is not saved yet. */
  static final String NEW_RECORD_ID = "new";

  @Override
  public NeoResponse handle(NeoContext context) {
    // Evaluated at request entry, while the request runs as the account owner.
    if (!isFlagEnabled()) {
      return SepaRemittancesFlag.featureDisabled();
    }
    NeoEndpointType endpoint = context.getEndpointType();
    if (endpoint == NeoEndpointType.CALLOUT) {
      return RemittanceNameCallout.answer(this);
    }
    if (endpoint == NeoEndpointType.ACTION
        && RemittanceHeaderActions.serves(context.getFieldName())) {
      return RemittanceHeaderActions.dispatch(this, context);
    }
    OBContext.setAdminMode(true);
    try {
      if (endpoint == NeoEndpointType.SELECTOR) {
        return RemittanceHeaderSelectors.handle(this, context.getFieldName(),
            context.getQueryParams());
      }
      if (NeoEndpointTypes.isCrud(context)) {
        return RemittanceHeaderWrites.validate(this, context);
      }
      return null;
    } catch (JSONException e) {
      log.warn("remittance hook: unreadable request body: {}", e.getMessage());
      return NeoResponse.error(HttpServletResponse.SC_BAD_REQUEST, "Invalid request body");
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * DEFAULTS (ETP-6516): a new remittance starts with no account, no type and no name. The
   * account and type columns have no AD default, so the generic resolver falls back to the first
   * combo option it finds (Classic parity); this window drops both, and the type depends on the
   * account anyway. A default name that is blank or has the shape of a suggestion is dropped too;
   * its suggestion travels as {@code name$_placeholder} instead ({@link RemittanceNameCallout}).
   *
   * <p>CRUD (ETP-6247): nothing. A remittance created through GO keeps
   * {@code EM_Etar_Automaticprocess = N}: it is processed without the automatic settlement and
   * settled by «Cobrada» ({@link RemittanceStatusAction}).
   */
  @Override
  public NeoResponse afterHandle(NeoContext context) {
    if (context.getEndpointType() != NeoEndpointType.DEFAULTS) {
      return null;
    }
    NeoResponse previous = context.getPreviousResult();
    JSONObject defaults = previous != null && previous.getBody() != null
        ? previous.getBody().optJSONObject("defaults")
        : null;
    if (defaults == null) {
      return null;
    }
    OBContext.setAdminMode(true);
    try {
      boolean changed = false;
      // ETP-6516: a new remittance starts with NO account and NO type, whichever account the
      // generic first-option fallback found, so the user chooses them (the type follows the
      // account). The generic fallback itself is unchanged; this window overrides its answer.
      for (String key : List.of(FIELD_ACCOUNT, FIELD_TYPE)) {
        changed |= defaults.remove(key) != null;
        changed |= defaults.remove(key + "$_identifier") != null;
      }
      changed |= dropSuggestedNameDefault(defaults);
      String placeholder = RemittanceNameCallout.placeholderForDefaults(this,
          RemittanceNameCallout.stringOf(defaults.opt(FIELD_DUE_DATE)));
      if (placeholder != null) {
        defaults.put(RemittanceNameCallout.NAME_PLACEHOLDER_KEY, placeholder);
        changed = true;
      }
      return changed ? NeoResponse.ok(previous.getBody()) : null;
    } catch (RuntimeException | JSONException e) {
      log.warn("remittance defaults: could not adjust the defaults: {}", e.getMessage());
      return null;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * ETP-6516: the name starts EMPTY (its suggestion is the placeholder). A default name that is
   * blank or has the shape of a suggestion is dropped; any other default is left alone.
   */
  private static boolean dropSuggestedNameDefault(JSONObject defaults) {
    Object name = defaults.opt(FIELD_NAME);
    if (name == null) {
      return false;
    }
    String text = RemittanceNameCallout.stringOf(name);
    if (StringUtils.isNotBlank(text) && !RemittanceNameSuggestion.isSuggestion(text)) {
      return false;
    }
    defaults.remove(FIELD_NAME);
    return true;
  }

  /**
   * MCP create: fills the suggested name before MCP's mandatory pre-check, which runs before
   * {@link #handle}. Idempotent; never overwrites a sent name; never throws.
   */
  @Override
  public void resolveServerCreateFields(NeoContext context) {
    JSONObject body = context != null ? context.getRequestBody() : null;
    if (body == null || !isFlagEnabled()) {
      return;
    }
    OBContext.setAdminMode(true);
    try {
      RemittanceNameCallout.fillSuggestedName(this, body);
    } catch (RuntimeException | JSONException e) {
      log.debug("remittance create: no name suggested: {}", e.getMessage());
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * The «Seleccionar desde factura» actions ({@link RemittanceDueItems}): {@code availableDueItems}
   * (read), {@code selectDueItems} and {@code syncDueItems} (write, POST only). The record id is
   * the remittance.
   */
  @Override
  public Map<String, NeoActionContract> actionContracts() {
    Map<String, NeoActionContract> contracts = new LinkedHashMap<>();
    RemittanceDueItems.addContracts(contracts);
    RemittanceLineRefresh.addContract(contracts);
    RemittanceProcessAction.addContract(contracts);
    RemittanceSepaFileData.addContract(contracts);
    RemittanceFileAction.addContracts(contracts);
    RemittanceStatusAction.addContracts(contracts);
    RemittanceReturnAction.addContracts(contracts);
    RemittanceAccountPreparation.addContract(contracts);
    return contracts;
  }

  @Override
  public boolean servesActions() {
    return true;
  }

  /** Seam over {@link RemittanceProcessAction#process}. */
  NeoResponse processRemittance(Remittance remittance, JSONObject params) throws JSONException {
    return RemittanceProcessAction.process(remittance, params);
  }

  /** Seam over {@link RemittanceProcessAction#reactivate}. */
  NeoResponse reactivateRemittance(Remittance remittance) throws JSONException {
    return RemittanceProcessAction.reactivate(remittance);
  }

  /** Seam over {@link RemittanceDueItems#available}. */
  NeoResponse availableDueItems(Remittance remittance, JSONObject params) throws JSONException {
    return RemittanceDueItems.available(remittance, params);
  }

  /** Seam over {@link RemittanceDueItems#select}. */
  NeoResponse selectDueItems(Remittance remittance, JSONObject params) throws JSONException {
    return RemittanceDueItems.select(remittance, params);
  }

  /** Seam over {@link RemittanceDueItems#sync}. */
  NeoResponse syncDueItems(Remittance remittance, JSONObject params) throws JSONException {
    return RemittanceDueItems.sync(remittance, params);
  }

  /** Seam over {@link RemittanceLineRefresh#refresh}. */
  NeoResponse refreshLine(Remittance remittance, JSONObject params) throws JSONException {
    return RemittanceLineRefresh.refresh(remittance, params);
  }

  @Override
  public Set<String> protectedCreateCalloutFields(NeoContext context) {
    return Set.of(FIELD_ACCOUNT);
  }

  /**
   * Whether the stored IBAN is valid for the stored country: the account form's own pair check
   * ({@link FinancialAccountCountrySupport#validateIbanCountryPair}), so an account the form would
   * refuse to save is never used for a SEPA file. No country is invalid here.
   */
  static boolean hasValidIban(FIN_FinancialAccount account) {
    String iban = FinancialAccountCountrySupport.normalizeIban(account.getIBAN());
    return !iban.isEmpty() && account.getCountry() != null
        && FinancialAccountCountrySupport.validateIbanCountryPair(iban, account.getCountry()) == null;
  }

  boolean isTypeAvailable(FIN_FinancialAccount account, RemittanceType type) {
    return RemittanceSepaProvisioning.isProvisionedType(type)
        && RemittanceSepaProvisioning.hasActiveLink(account, type.getPaymentMethod());
  }

  // ---------------------------------------------------------------------------
  // Callouts
  // ---------------------------------------------------------------------------

  /**
   * The callout request body. The CALLOUT pre-hook context carries none: the endpoint reads the
   * stream itself, later, in the default action. This handler answers every callout itself, so the
   * default action never runs and reading the stream here is safe.
   */
  JSONObject readCalloutBody() throws IOException {
    HttpServletRequest request = currentRequest();
    if (request == null) {
      return null;
    }
    try {
      String raw = NeoRequestBodyParser.readRequestBody(request);
      if (StringUtils.isBlank(raw)) {
        return null;
      }
      return NeoRequestBodyParser.parseJsonObjectSafely(raw);
    } catch (MalformedJsonException e) {
      // Oversized or malformed: no body. An IOException still propagates, as it always did.
      return null;
    }
  }

  // ---------------------------------------------------------------------------
  // Seams
  // ---------------------------------------------------------------------------

  boolean isFlagEnabled() {
    return SepaRemittancesFlag.isEnabled();
  }

  Remittance loadRemittance(String id) {
    return StringUtils.isBlank(id) ? null : TenantOwnership.loadOwned(Remittance.class, id);
  }

  /** Refresh after acquiring the row lock so validation sees the latest account and status. */
  void lockRemittance(Remittance remittance) {
    OBDal.getInstance().getSession().refresh(remittance,
        new LockOptions(LockMode.PESSIMISTIC_WRITE));
  }

  /**
   * Whether the role may edit financial accounts: write access ({@code PUT}) to the
   * {@value FinancialAccountHandler#SPEC} spec's window, the same tiered check the servlet applies
   * to a request on that spec ({@link NeoAccessHelper#hasWindowAccessForSpec}). Guards the
   * creditor identifier's account default, a write on {@code FIN_FINANCIAL_ACCOUNT} that the
   * remittance actions run in admin mode (ETP-6247).
   */
  boolean canWriteFinancialAccount() {
    SFSpec spec = NeoServletSupport.findSpec(FinancialAccountHandler.SPEC);
    return spec != null && NeoAccessHelper.hasWindowAccessForSpec(spec, "PUT");
  }

  @Override
  FIN_FinancialAccount loadAccount(String id) {
    return TenantOwnership.loadOwned(FIN_FinancialAccount.class, id);
  }

  /** Seam: rolls back a refused write, unless a batch owns the transaction (it rolls back all). */
  void rollbackRefusedWrite() {
    NeoErrorResponses.rollbackUnlessBatchOwned();
  }

  RemittanceType loadType(String id) {
    return TenantOwnership.loadOwned(RemittanceType.class, id);
  }

  /** The client's stored creditor business code ({@link RemittanceSepaProvisioning}), raw. */
  String creditorBusinessCode(FIN_FinancialAccount account) {
    return RemittanceSepaProvisioning.creditorBusinessCode(account.getClient());
  }

  /** The creditor identifier saved on the account, normalized, valid or not; {@code null} when none. */
  String storedCreditorId(FIN_FinancialAccount account) {
    return RemittanceCreditorId.stored(account);
  }

  /** Saves a validated creditor identifier on the remittance, its own copy (ETP-6247). */
  void storeRemittanceCreditorId(Remittance remittance, String normalized) {
    remittance.set(RemittanceCreditorId.REMITTANCE_PROPERTY, normalized);
    OBDal.getInstance().save(remittance);
    OBDal.getInstance().flush();
  }

  /** Saves a validated creditor identifier on the account (ETP-6247). */
  void storeCreditorId(FIN_FinancialAccount account, String normalized) {
    RemittanceCreditorId.store(account, normalized);
  }

  Organization loadOrganization(String id) {
    return TenantOwnership.loadOwned(Organization.class, id);
  }

  /** The organization's own information (no parent fallback), as Classic's SEPA file reads it. */
  OrganizationInformation loadOrganizationInfo(Organization organization) {
    List<OrganizationInformation> infos = organization.getOrganizationInformationList();
    return infos == null || infos.isEmpty() ? null : infos.get(0);
  }

  /** Today in the server's default time zone. A seam, so tests can pin the day. */
  LocalDate today() {
    return LocalDate.now();
  }

  String currentLanguage() {
    return com.etendoerp.go.schemaforge.util.NeoLanguage.currentCode();
  }

  String currentClientId() {
    return OBContext.getOBContext().getCurrentClient().getId();
  }

  HttpServletRequest currentRequest() {
    return RequestContext.get() != null ? RequestContext.get().getRequest() : null;
  }

  /** The id of a body or entity reference: a plain id, a {@code {id}} object, or an entity. */
  static String idOf(Object value) {
    if (value == null || JSONObject.NULL.equals(value)) {
      return null;
    }
    if (value instanceof BaseOBObject) {
      return (String) ((BaseOBObject) value).getId();
    }
    if (value instanceof JSONObject) {
      return StringUtils.trimToNull(((JSONObject) value).optString("id", null));
    }
    return StringUtils.trimToNull(value.toString());
  }
}
