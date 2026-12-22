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

package com.etendoerp.go.schemaforge.email;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.base.exception.OBException;
import org.openbravo.dal.core.OBContext;
import org.openbravo.model.ad.access.User;

import com.etendoerp.go.common.ConfigPropertyReader;
import com.etendoerp.go.payment.TenantPlanService;
import com.etendoerp.go.portal.PortalDocumentKind;
import com.etendoerp.go.portal.PortalLinkService;
import com.etendoerp.go.schemaforge.email.render.EmailContent;
import com.etendoerp.go.schemaforge.email.render.EmailDates;
import com.etendoerp.go.schemaforge.email.render.EmailEscape;
import com.etendoerp.go.schemaforge.email.render.EmailFooter;
import com.etendoerp.go.schemaforge.email.render.EmailLayout;
import com.etendoerp.go.schemaforge.email.render.EmailMessages;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;

/**
 * Base contract for document-send transactional emails resolved from trusted server records.
 */
public class DefaultDocumentSendEmailContract implements EmailContract {

  private static final Logger log = LogManager.getLogger();

  /**
   * Provider template that renders caller-supplied {@code subject}/{@code body} instead of
   * carrying copy of its own.
   */
  public static final String CONTENT_TEMPLATE = "custom";

  /**
   * Provider template used by the document-send family when no contract overrides it.
   * <p>
   * ETP-4786: this was {@code "document"}, a template the provider gateway does not expose. The
   * gateway answered every send with
   * {@code 400 Unknown template 'document'. Available: ['reset-password', 'login-alert',
   * 'invoice', 'custom']}, surfacing in the UI as "the email provider could not send the
   * document". {@code custom} is the bring-your-own-content template, so this contract also
   * supplies {@code subject} and {@code body} (see {@link #buildTemplateData}). Override with
   * {@link #PROP_DOCUMENT_TEMPLATE} once the gateway publishes a branded document template.
   */
  public static final String DEFAULT_TEMPLATE = CONTENT_TEMPLATE;

  public static final String PROP_DOCUMENT_TEMPLATE =
      "etendo.go.email.provider.documentTemplate";
  public static final String ENV_DOCUMENT_TEMPLATE =
      "ETGO_EMAIL_PROVIDER_DOCUMENT_TEMPLATE";

  /**
   * Anti-abuse throttle ceilings, per rolling hour.
   *
   * <p>ETP-5003: these were inline literals, which made a repeated test send indistinguishable from
   * abuse — {@code perRecord} in particular allows only 3 sends of the <b>same</b> document per
   * hour, so re-sending one invoice while checking a template change locks the record out. The
   * defaults below are the production values and are unchanged; each can be raised per environment
   * so a developer never has to edit and recompile this class to unblock themselves.</p>
   *
   * <p>Raising a limit does not carry the old counter over: {@code DalEmailSafetyStore} matches a
   * throttle row on {@code maxAttempts} and {@code windowSeconds} as well as on scope and bucket,
   * so a changed ceiling starts a fresh row at zero.</p>
   */
  static final int DEFAULT_MAX_PER_TENANT = 100;
  static final int DEFAULT_MAX_PER_USER = 50;
  static final int DEFAULT_MAX_PER_RECORD = 3;
  static final int DEFAULT_MAX_PER_RECIPIENT = 20;
  static final int DEFAULT_MAX_PER_DOMAIN = 200;

  /** Global rate is a burst guard rather than a per-actor quota, so it stays fixed. */
  private static final int DEFAULT_MAX_GLOBAL = 2000;
  private static final int GLOBAL_WINDOW_SECONDS = 60;
  private static final int THROTTLE_WINDOW_SECONDS = 3600;

  public static final String PROP_MAX_PER_TENANT = "etendo.go.email.throttle.maxPerTenant";
  public static final String PROP_MAX_PER_USER = "etendo.go.email.throttle.maxPerUser";
  public static final String PROP_MAX_PER_RECORD = "etendo.go.email.throttle.maxPerRecord";
  public static final String PROP_MAX_PER_RECIPIENT = "etendo.go.email.throttle.maxPerRecipient";
  public static final String PROP_MAX_PER_DOMAIN = "etendo.go.email.throttle.maxPerDomain";
  public static final String ENV_MAX_PER_TENANT = "ETGO_EMAIL_THROTTLE_MAX_PER_TENANT";
  public static final String ENV_MAX_PER_USER = "ETGO_EMAIL_THROTTLE_MAX_PER_USER";
  public static final String ENV_MAX_PER_RECORD = "ETGO_EMAIL_THROTTLE_MAX_PER_RECORD";
  public static final String ENV_MAX_PER_RECIPIENT = "ETGO_EMAIL_THROTTLE_MAX_PER_RECIPIENT";
  public static final String ENV_MAX_PER_DOMAIN = "ETGO_EMAIL_THROTTLE_MAX_PER_DOMAIN";

  /**
   * ETP-6784: a trial (free-plan) tenant also has a daily ceiling per tenant, on top of the hourly
   * ones, because a trial account must not be able to send hundreds of emails in Etendo's name.
   * Paying tenants have no daily ceiling.
   */
  static final int DEFAULT_MAX_PER_TENANT_FREE_DAILY = 30;
  private static final int DAILY_WINDOW_SECONDS = 86400;
  /** System property that overrides the trial tenant's daily ceiling. */
  public static final String PROP_MAX_PER_TENANT_FREE_DAILY =
      "etendo.go.email.throttle.maxPerTenantFreeDaily";
  /** Environment variable that overrides the trial tenant's daily ceiling. */
  public static final String ENV_MAX_PER_TENANT_FREE_DAILY =
      "ETGO_EMAIL_THROTTLE_MAX_PER_TENANT_FREE_DAILY";

  /** {@code reasonCode} of a send refused because a recipient is not a contact (ETP-6784). */
  public static final String REASON_RECIPIENT_NOT_CONTACT = "RECIPIENT_NOT_CONTACT";

  private static final String DOCUMENT_RECORD_NOT_FOUND = "Email document record was not found";

  /** {@code DocStatus} of a completed document: the only one most windows send (ETP-6013). */
  protected static final String STATUS_COMPLETED = "CO";
  /** {@code DocStatus} of a draft. */
  protected static final String STATUS_DRAFT = "DR";
  /** {@code AD_MESSAGE}: only completed documents can be emailed ({0} number, {1} status). */
  public static final String MSG_ONLY_COMPLETED = "ETGO_EmailOnlyCompleted";
  /** {@code AD_MESSAGE}: a draft cannot be emailed ({0} number, {1} status). */
  public static final String MSG_NOT_FOR_DRAFT = "ETGO_EmailNotForDraft";
  /**
   * HTTP status of a send refused by the document's status: the request is fine, the document's
   * state is what conflicts, as for the MCP's {@code no_pdf} answer.
   */
  public static final int STATUS_NOT_SENDABLE = 409;
  private static final String SPEC_ACCESS_DENIED = "Access denied to spec for current role";
  private static final String FIELD_SUBJECT = "subject";
  private static final String FIELD_BODY = "body";

  /** Suffix every document-send contract name carries, mirroring the frontend's own rule. */
  private static final String CONTRACT_NAME_SUFFIX = "-send";

  private final String name;
  private final String template;
  private final String documentType;
  private final String documentNumberAlias;
  private final boolean includeAmount;
  private final EmailDocumentRecordResolver documentResolver;
  private final String specName;

  protected DefaultDocumentSendEmailContract(String name, String documentType,
      EmailDocumentRecordResolver documentResolver) {
    this(name, resolveDefaultTemplate(), documentType, null, false, documentResolver);
  }

  protected DefaultDocumentSendEmailContract(String name, String template, String documentType,
      String documentNumberAlias,
      EmailDocumentRecordResolver documentResolver) {
    this(name, template, documentType, documentNumberAlias, false, documentResolver);
  }

  protected DefaultDocumentSendEmailContract(String name, String template, String documentType,
      String documentNumberAlias, boolean includeAmount,
      EmailDocumentRecordResolver documentResolver) {
    this.name = StringUtils.trimToNull(name);
    this.template = StringUtils.trimToNull(template);
    this.documentType = StringUtils.trimToNull(documentType);
    this.documentNumberAlias = StringUtils.trimToNull(documentNumberAlias);
    this.includeAmount = includeAmount;
    this.documentResolver = Objects.requireNonNull(documentResolver, "documentResolver");
    // Inverts the frontend's `${windowName}-send` contract-name convention to recover the
    // window (NEO spec) this contract serves; null when the name carries no suffix.
    this.specName = this.name == null || !this.name.endsWith(CONTRACT_NAME_SUFFIX) ? null
        : StringUtils.trimToNull(
            this.name.substring(0, this.name.length() - CONTRACT_NAME_SUFFIX.length()));
  }

  /**
   * Resolves the provider template used by contracts that do not pin one of their own.
   *
   * @return configured document template, or {@link #DEFAULT_TEMPLATE} when unset
   */
  static String resolveDefaultTemplate() {
    return StringUtils.defaultIfBlank(ConfigPropertyReader.readConfigValue(PROP_DOCUMENT_TEMPLATE,
        ENV_DOCUMENT_TEMPLATE, null), DEFAULT_TEMPLATE);
  }

  /**
   * Reads a throttle ceiling from configuration, falling back to the production default.
   *
   * <p>A malformed or non-positive override is ignored rather than honoured: a typo that parsed as
   * zero would clamp to a single attempt per hour and read as the email system being broken.</p>
   *
   * @param propertyName Openbravo property name
   * @param envName environment variable name
   * @param defaultValue production ceiling used when nothing overrides it
   * @return the configured ceiling, or {@code defaultValue}
   */
  static int maxAttempts(String propertyName, String envName, int defaultValue) {
    String configured = ConfigPropertyReader.readConfigValue(propertyName, envName, null);
    if (StringUtils.isBlank(configured)) {
      return defaultValue;
    }
    try {
      int parsed = Integer.parseInt(configured.trim());
      return parsed > 0 ? parsed : defaultValue;
    } catch (NumberFormatException e) {
      log.warn("Ignoring non-numeric email throttle override {}={}, using {}", propertyName,
          configured, defaultValue);
      return defaultValue;
    }
  }

  @Override
  public String getName() {
    return name;
  }

  /**
   * {@inheritDoc}
   *
   * <p>Every contract in the document-send family opts in: these are documents a tenant's own
   * operator emailed to a business partner, and the whole point of ETP-5069 is that the
   * document's own window can show what was sent, to whom and when. The account/auth contracts
   * (invitation, reset password, login alert, organization joined) are NOT part of this family
   * and keep the interface default of {@code false}.</p>
   */
  @Override
  public boolean logsSendHistory() {
    return true;
  }

  /**
   * {@inheritDoc}
   *
   * <p>Derived from the contract name rather than declared per subclass, because the frontend
   * already builds the contract name from the window name the same way — see
   * {@code resolveDocumentEmailContract(windowName)} in {@code documentEmailSend.js}, which is
   * literally {@code `${windowName}-send`}. Inverting that one rule here keeps a single
   * convention instead of a per-contract lookup table that could drift from it.</p>
   *
   * <p>The one contract whose name predates the convention is {@code return-to-vendor-send},
   * whose window is {@code return-to-vendor-shipment}; it therefore derives the spec name
   * {@code return-to-vendor}, which resolves no window. Harmless today — that window has no send
   * trigger at all (ETP-4717 removed it precisely because the names disagree) — and the column
   * is nullable and best-effort. A subclass can override this method if it ever needs to.</p>
   */
  @Override
  public String getSpecName() {
    return specName;
  }

  @Override
  public EmailAuthorizationResult authorize(EmailContractCommand command) {
    EmailAuthorizationResult validation = EmailContractCommandSupport.validateCommand(command,
        EmailContractCommandSupport.FIELD_RECORD_ID);
    if (!validation.isAllowed()) {
      return validation;
    }
    // ETP-5205 — sending is a write on the document's window (it emails the customer and the
    // client caches the PDF as the main attachment first). The email-contracts endpoint is
    // dispatched before the spec router, so the router's write-tier check never runs here:
    // a Solo-Lectura role must be refused explicitly. Checked before resolving the document so a
    // denied role learns nothing about the record. 403 maps to UNAUTHORIZED, which the send
    // modal already translates.
    if (!canWriteSpec()) {
      return EmailAuthorizationResult.rejected(403, SPEC_ACCESS_DENIED);
    }
    Optional<EmailDocumentRecord> document = resolveDocument(command);
    if (!document.isPresent()) {
      return EmailAuthorizationResult.rejected(404, DOCUMENT_RECORD_NOT_FOUND);
    }
    // ETP-6013 — the status rule lives here, on the one path every channel goes through (the SPA's
    // REST send and the MCP tool), not only in the UI that hides the button. A document completed,
    // printed and then reactivated still has its old PDF: the status decides, not the PDF.
    Optional<String> refusal = statusRefusal(document.get(), EmailContractCommandSupport.text(
        command, EmailContractCommandSupport.FIELD_LANGUAGE));
    return refusal.isPresent()
        ? EmailAuthorizationResult.rejected(STATUS_NOT_SENDABLE, refusal.get())
        : EmailAuthorizationResult.allowed();
  }

  /**
   * Why this document cannot be emailed in its current status, if it cannot (ETP-6013).
   *
   * <p>A caller that answers before sending — the MCP preview — asks here, so it refuses with the
   * same rule and the same words as {@link #authorize}. Empty when the document is sendable, when
   * its resolver reports no status, and when it cannot be resolved (that is a 404, answered by the
   * caller's own lookup).</p>
   *
   * @param recordId the document id
   * @param language the language of the message, such as {@code es_ES}; blank falls back to the
   *                 request language
   * @return the translated refusal, or empty
   */
  public Optional<String> statusRefusal(String recordId, String language) {
    Optional<EmailDocumentRecord> document = documentResolver.resolve(recordId);
    return document.isPresent() ? statusRefusal(document.get(), language) : Optional.empty();
  }

  private Optional<String> statusRefusal(EmailDocumentRecord document, String requestedLanguage) {
    return DocumentSendStatusGate.refusal(document, requestedLanguage, this::isSendableStatus,
        unsendableStatusMessageKey());
  }

  /**
   * Per-contract declaration of the statuses a document can be emailed in (ETP-6013).
   *
   * <p>Mirrors what the application offers: the document windows show "Enviar" only on a completed
   * document ({@code isCompleted}, {@code documentStatus === 'CO'}), so that is the default. A
   * contract whose window offers it in other statuses overrides this (the sales quotation: any status
   * but draft).</p>
   *
   * @param documentStatus the document's {@code DocStatus} code, never {@code null}
   * @return {@code true} when the document can be emailed in that status
   */
  protected boolean isSendableStatus(String documentStatus) {
    return STATUS_COMPLETED.equals(documentStatus);
  }

  /**
   * Per-contract declaration of the {@code AD_MESSAGE} that refuses a send by status, with
   * {@code {0}} the document number and {@code {1}} the status name. Overridden together with
   * {@link #isSendableStatus} so the sentence describes the rule the contract declares.
   *
   * @return the message key
   */
  protected String unsendableStatusMessageKey() {
    return MSG_ONLY_COMPLETED;
  }

  /**
   * Whether the current role may write through this contract's window (ETP-5205).
   *
   * <p>Delegates to {@link NeoAccessHelper#canWriteSpec(String)} with {@link #getSpecName()}:
   * full access passes, Solo Lectura or no access is denied, and so is a contract whose spec
   * name resolves no active spec (fail closed). Overridable so unit tests can exercise
   * {@link #authorize} without the DAL.</p>
   *
   * @return {@code true} if the current role has write access to the document's spec
   */
  protected boolean canWriteSpec() {
    return NeoAccessHelper.canWriteSpec(getSpecName());
  }

  /**
   * Per-contract hook: the document-send family accepts recipient edits by default.
   *
   * @return {@code true} when {@code recipientEdits} is accepted
   */
  protected boolean isRecipientEditingEnabled() {
    return true;
  }

  /**
   * Per-contract hook: maximum number of recipients across the to and cc channels.
   *
   * @return maximum total recipient count
   */
  protected int maxRecipientsTotal() {
    return 10;
  }

  /**
   * The subject and message the send modal prefills for a document, composed from this contract's
   * own catalog (ETP-5715).
   *
   * <p>The modal composes the same two texts client-side and posts them back as
   * {@code messageEdits}; {@code defaultCopyInSync.test.js} keeps both ends saying the same thing.
   * A caller that cannot render the modal (the MCP) asks here instead, so it never keeps a third
   * copy. The message is the greeting, a blank line and the body sentence, as plain text with
   * {@code **bold**} markers: it travels as {@code messageEdits}, which escapes it and renders the
   * markers, so nothing in it is HTML.</p>
   *
   * @param recordId the document id
   * @param language the language of the copy, such as {@code es_ES}; blank falls back to Spanish
   * @return the defaults, or empty when the document cannot be resolved
   */
  public Optional<EmailSendDefaults> sendDefaults(String recordId, String language) {
    return documentResolver.resolve(recordId).map(document -> new EmailSendDefaults(
        buildSubject(document, language), buildDefaultMessage(document, language),
        EmailContractCommandSupport.isValidEmail(document.getRecipientEmail())
            ? document.getRecipientEmail().trim() : null,
        maxRecipientsTotal()));
  }

  private String buildDefaultMessage(EmailDocumentRecord document, String language) {
    String body = EmailMessages.get(DocumentSendCopy.bodyKey(name, language), language,
        documentTypeLabel(document, language),
        document.getDocumentNumber());
    String recipientName = StringUtils.trimToNull(document.getRecipientName());
    return recipientName == null ? body
        : EmailMessages.get("document.greeting", language, recipientName) + "\n\n" + body;
  }

  @Override
  public EmailRecipientResolution resolveRecipient(EmailContractCommand command) {
    Optional<EmailDocumentRecord> document = resolveDocument(command);
    if (!document.isPresent()) {
      return EmailRecipientResolution.rejected(404, DOCUMENT_RECORD_NOT_FOUND);
    }
    Optional<EmailRecipientEdits> edits;
    try {
      edits = EmailRecipientEdits.fromBody(command.getBody());
    } catch (EmailRecipientEdits.InvalidRecipientEditsException e) {
      return EmailRecipientResolution.rejected(400, e.getMessage());
    }
    if (edits.isPresent() && !isRecipientEditingEnabled()) {
      return EmailRecipientResolution.rejected(400,
          "recipientEdits is not accepted by this contract");
    }
    List<String> baseTo = new ArrayList<>();
    String baseEmail = document.get().getRecipientEmail();
    if (EmailContractCommandSupport.isValidEmail(baseEmail)) {
      baseTo.add(baseEmail);
    }
    if (!edits.isPresent()) {
      if (baseTo.isEmpty()) {
        return EmailRecipientResolution.noRecipient("Document has no recipient email");
      }
      return EmailRecipientResolution.serverResolved(baseTo.get(0));
    }
    EmailRecipientResolution notContact = refuseNonContactRecipients(command, document.get(),
        edits.get(), baseTo);
    if (notContact != null) {
      return notContact;
    }
    EmailRecipientSet finalSet = edits.get().applyTo(baseTo);
    if (finalSet.isToEmpty()) {
      return EmailRecipientResolution.noRecipient("Final recipient list is empty");
    }
    if (finalSet.totalCount() > maxRecipientsTotal()) {
      return EmailRecipientResolution.rejected(400,
          "Recipient count exceeds the maximum of " + maxRecipientsTotal());
    }
    return EmailRecipientResolution.serverResolved(finalSet);
  }

  /**
   * ETP-6784: on a trial tenant, a caller can add only the document's contacts or its own address.
   *
   * <p>The allowed set is the business partner's contacts, the operator's own address and the base
   * address already on the record. One address outside it refuses the whole send, so nothing goes
   * out partially. Removals are not checked: they only narrow the list. The refusal names no
   * address, so it is not an oracle to learn which addresses are contacts. Paying tenants are not
   * restricted.</p>
   *
   * @return the rejection, or {@code null} when the edits may go on
   */
  private EmailRecipientResolution refuseNonContactRecipients(EmailContractCommand command,
      EmailDocumentRecord document, EmailRecipientEdits edits, List<String> baseTo) {
    List<String> added = new ArrayList<>(edits.getToAdd());
    added.addAll(edits.getCcAdd());
    if (added.isEmpty() || !isRecipientRestrictedTenant(document.getClientId())) {
      return null;
    }
    Set<String> allowed = new HashSet<>(
        BusinessPartnerContactEmails.comparableKeys(contactEmails(document)));
    allowed.addAll(BusinessPartnerContactEmails.comparableKeys(baseTo));
    allowed.addAll(BusinessPartnerContactEmails.comparableKeys(
        Collections.singletonList(operatorEmail())));
    int refused = 0;
    for (String address : added) {
      if (!allowed.contains(BusinessPartnerContactEmails.key(address))) {
        refused++;
      }
    }
    if (refused == 0) {
      return null;
    }
    // follow-up: Alert on document email abuse signals. No address, subject or message in the log.
    log.warn("Document email refused: recipient not a contact (tenant={}, user={}, contract={},"
        + " count={})", document.getClientId(), currentUserId(), name, refused);
    JSONObject extra = new JSONObject();
    try {
      extra.put("reasonCode", REASON_RECIPIENT_NOT_CONTACT);
    } catch (JSONException e) {
      extra = null; // degrade to no extra rather than fail the rejection
    }
    // follow-up: Verify non-contact recipient addresses for trial tenants
    return EmailRecipientResolution.rejected(400,
        "Recipient is not a contact of the document's business partner", extra);
  }

  /**
   * Whether this tenant is on a trial (free) plan, so its recipients and daily volume are limited.
   *
   * <p>Fails closed: {@link TenantPlanService#resolvePlan} degrades to free when the plan cannot be
   * read. Overridable so unit tests can exercise the rule without the DAL.</p>
   *
   * @param clientId the document's tenant
   * @return {@code true} when the tenant is on the free plan
   */
  protected boolean isRecipientRestrictedTenant(String clientId) {
    return TenantPlanService.PLAN_FREE.equals(new TenantPlanService().resolvePlan(clientId));
  }

  /**
   * The addresses of the document's business partner: its own email and its active contacts.
   * Empty when they cannot be read, so the restriction then allows only the base address and the
   * operator's own. Overridable for unit tests.
   *
   * @param document the document being sent
   * @return the addresses as stored; never {@code null}
   */
  protected List<String> contactEmails(EmailDocumentRecord document) {
    if (document == null) {
      return new ArrayList<>();
    }
    try {
      return readContactsAsAdmin(document);
    } catch (RuntimeException e) {
      // Safe to continue: the empty list refuses every added address (fail closed). This is a
      // plain SELECT, so nothing of ours is pending on the session; if the session were left
      // unusable, the audit write that precedes the provider call would fail and nothing is sent.
      log.warn("Could not read the contacts of the document's business partner: {}", e.getMessage());
      return new ArrayList<>();
    }
  }

  private static List<String> readContactsAsAdmin(EmailDocumentRecord document) {
    OBContext.setAdminMode(false);
    try {
      return BusinessPartnerContactEmails.find(document.getClientId(),
          document.getBusinessPartnerId());
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * The session user's own login address, which a trial user may copy. It is the user name the
   * account signed up with, not {@code AD_User.EMAIL}, which the user can change.
   * Overridable for unit tests.
   *
   * @return the address, or {@code null} when the user name is not an email address
   */
  protected String operatorEmail() {
    OBContext context = OBContext.getOBContext();
    User user = context == null ? null : context.getUser();
    String login = user == null ? null : StringUtils.trimToNull(user.getUsername());
    return EmailContractCommandSupport.isValidEmail(login) ? login : null;
  }

  private static String currentUserId() {
    OBContext context = OBContext.getOBContext();
    return context == null || context.getUser() == null ? null : context.getUser().getId();
  }

  @Override
  public EmailContractResolution resolve(EmailContractCommand command,
      EmailRecipientResolution recipient) {
    Optional<EmailDocumentRecord> document = resolveDocument(command);
    if (!document.isPresent()) {
      return EmailContractResolution.rejected(404,
          TransactionalEmailService.STATUS_VALIDATION_FAILED,
          DOCUMENT_RECORD_NOT_FOUND);
    }
    Optional<String> downloadLink = resolveDownloadLink(command, document.get());
    if (!downloadLink.isPresent()) {
      return EmailContractResolution.rejected(400,
          TransactionalEmailService.STATUS_VALIDATION_FAILED,
          "Document download link is not configured");
    }
    Optional<EmailMessageEdits> messageEdits;
    try {
      messageEdits = EmailMessageEdits.fromBody(command.getBody());
    } catch (EmailMessageEdits.InvalidMessageEditsException e) {
      JSONObject extra = new JSONObject();
      try {
        extra.put("reasonCode", e.getReasonCode());
        extra.put("maxSubjectLength", EmailMessageEdits.MAX_SUBJECT_LENGTH);
        extra.put("maxMessageLength", EmailMessageEdits.MAX_MESSAGE_LENGTH);
      } catch (JSONException je) {
        extra = null; // degrade to no extra rather than fail the rejection
      }
      return EmailContractResolution.rejected(400,
          TransactionalEmailService.STATUS_VALIDATION_FAILED, e.getMessage(), extra);
    }
    // ETP-5003 — every document email now renders through the shared layout, so there is no
    // branded-template branch left: an edited send and an untouched one produce the same design.
    // Before this, editing the message silently downgraded a branded invoice to two bare
    // paragraphs.
    String language = EmailContractCommandSupport.text(command,
        EmailContractCommandSupport.FIELD_LANGUAGE);
    if (StringUtils.isBlank(language)) {
      // ETP-5003 — a command with no language silently renders in Spanish (EmailMessages'
      // fallback). That is indistinguishable from a correct Spanish send, so an operator working
      // in English reads English on screen and the customer receives Spanish, with nothing
      // anywhere to explain it. It stays a fallback rather than a rejection — refusing to send an
      // invoice over a missing header field is worse than sending it in the default language — but
      // it must never again be silent.
      log.warn("Email contract {} received no language for record {}; falling back to Spanish. "
          + "The caller should post the operator's locale.", name,
          EmailContractCommandSupport.text(command, EmailContractCommandSupport.FIELD_RECORD_ID));
    }
    try {
      EmailRecipientSet recipients = recipient.getRecipientSet() != null
          ? recipient.getRecipientSet()
          : EmailRecipientSet.singleTo(recipient.getRecipient());
      // ETP-5003 — the gateway always sends from a verified noreply@ address, so without a
      // Reply-To the customer receiving this invoice or order has no way to answer the operator
      // who sent it. Derived from the session, never from the command body.
      String replyTo = EmailSenderIdentity.resolveReplyTo();
      // Resolved here, at the top of the send, rather than deep inside buildContent: a subclass's
      // hook may consult feature gates and hit the database, and that belongs where the command is
      // still in scope and the decision is readable.
      Optional<String> extraParagraphHtml =
          resolveAdditionalParagraphHtml(command, document.get(), language);
      // ETP-6209 — the customer portal link, for a contract that declared a portal document kind.
      // Minted pending: it becomes usable only in onDelivered, i.e. only if this email leaves.
      Optional<PortalLinkService.MintedLink> portalLink = DocumentSendPortalLink.mint(
          portalLinkService(), portalDocumentKind().orElse(null), document.get().getRecordId(),
          recipients, language, name);
      // ETP-6209 Part B — with a portal link the portal is the email's one call to action and the
      // download button goes: the portal shows the same printable. Branches only on whether a link
      // was minted, never on which contract this is; with no link the email is unchanged.
      return EmailContractResolution.ready(new EmailProviderRequest(recipients, CONTENT_TEMPLATE,
          buildTemplateData(document.get(), downloadLink.get(),
              DocumentSendPortalLink.callToAction(portalLink.orElse(null), downloadLink.get(),
                  language),
              language, messageEdits, replyTo, extraParagraphHtml),
          replyTo).withSendCorrelationId(portalLink.map(PortalLinkService.MintedLink::getId)
              .orElse(null)));
    } catch (JSONException e) {
      throw new OBException("Could not build document email payload for " + name, e);
    }
  }

  @Override
  public EmailDeliveryPolicy deliveryPolicy(EmailContractCommand command,
      EmailRecipientResolution recipient, EmailProviderRequest providerRequest) {
    String recordId = EmailContractCommandSupport.text(command,
        EmailContractCommandSupport.FIELD_RECORD_ID);
    Optional<EmailDocumentRecord> document = resolveDocument(command);
    String tenantId = document.map(EmailDocumentRecord::getClientId).orElse(null);
    String documentRecordId = EmailContractCommandSupport.firstNonBlank(
        document.map(EmailDocumentRecord::getRecordId).orElse(null), recordId);
    EmailRecipientSet finalRecipients = recipient.getRecipientSet() != null
        ? recipient.getRecipientSet()
        : providerRequest.getRecipients();
    return EmailDeliveryPolicy.serverDerived(
        resolveSendIdempotencyKey(tenantId, documentRecordId, finalRecipients,
            EmailMessageEdits.fromBodyQuietly(command == null ? null : command.getBody())),
        throttleRules(tenantId));
  }

  private List<EmailThrottleRule> throttleRules(String tenantId) {
    List<EmailThrottleRule> rules = new ArrayList<>(java.util.Arrays.asList(
            EmailThrottleRule.perTenant(maxAttempts(PROP_MAX_PER_TENANT, ENV_MAX_PER_TENANT,
                DEFAULT_MAX_PER_TENANT), THROTTLE_WINDOW_SECONDS),
            EmailThrottleRule.perUser(maxAttempts(PROP_MAX_PER_USER, ENV_MAX_PER_USER,
                DEFAULT_MAX_PER_USER), THROTTLE_WINDOW_SECONDS),
            EmailThrottleRule.perRecord(maxAttempts(PROP_MAX_PER_RECORD, ENV_MAX_PER_RECORD,
                DEFAULT_MAX_PER_RECORD), THROTTLE_WINDOW_SECONDS),
            EmailThrottleRule.perRecipient(maxAttempts(PROP_MAX_PER_RECIPIENT,
                ENV_MAX_PER_RECIPIENT, DEFAULT_MAX_PER_RECIPIENT), THROTTLE_WINDOW_SECONDS),
            EmailThrottleRule.perDomain(maxAttempts(PROP_MAX_PER_DOMAIN, ENV_MAX_PER_DOMAIN,
                DEFAULT_MAX_PER_DOMAIN), THROTTLE_WINDOW_SECONDS),
            EmailThrottleRule.global(DEFAULT_MAX_GLOBAL, GLOBAL_WINDOW_SECONDS)));
    if (isRecipientRestrictedTenant(tenantId)) {
      rules.add(EmailThrottleRule.perTenant(maxAttempts(PROP_MAX_PER_TENANT_FREE_DAILY,
          ENV_MAX_PER_TENANT_FREE_DAILY, DEFAULT_MAX_PER_TENANT_FREE_DAILY),
          DAILY_WINDOW_SECONDS));
    }
    return rules;
  }

  /**
   * Per-contract hook: extra copy appended after the body paragraph, as markup the subclass has
   * already escaped.
   *
   * <p><b>Empty by default, and that default is the guarantee.</b> Every contract that does not
   * override this produces a byte-identical email to the one it produced before the hook existed —
   * not because the caller is careful, but because there is nothing to append. No contract
   * overrides it today: the customer portal link, its first user (ETP-5267), moved to
   * {@link #portalDocumentKind()} in ETP-6209.
   *
   * <p>Rendered between the body copy and the summary block (see {@link #buildContent}). It is
   * <em>not</em> a second call to action: {@link EmailContent} carries one button, which belongs to
   * the document itself and which an operator's edited message must never be able to displace.
   *
   * @param command the send command, for a subclass that needs the record id
   * @param document the resolved document
   * @param language the recipient language
   * @return escaped markup to append, or empty to leave the email exactly as it was
   */
  protected Optional<String> resolveAdditionalParagraphHtml(EmailContractCommand command,
      EmailDocumentRecord document, String language) {
    return Optional.empty();
  }

  /**
   * Per-contract declaration: the kind of sales document this contract sends, when its email
   * should carry a customer portal link (ETP-6209).
   *
   * <p><b>Empty by default, and that default is the guarantee</b> that no other contract's email
   * changes and no link row is ever minted for it. The four sales contracts (quotation, order,
   * goods shipment, invoice — credit notes travel through the invoice one) override it. This base
   * class only asks whether a kind was declared; it never names a window, a table or a contract,
   * so the shared send path stays free of entity identity. Whether the link actually goes out is
   * still the {@code bp-portal-link} flag's decision, evaluated inside
   * {@link PortalLinkService#mintForSend} for the sending account.
   *
   * @return the declared kind, or empty for a contract whose email carries no portal link
   */
  protected Optional<PortalDocumentKind> portalDocumentKind() {
    return Optional.empty();
  }

  /**
   * {@inheritDoc}
   *
   * <p>For a contract that declares a portal document kind: {@code portalLink} says whether the
   * email that left carried the customer portal link (one was minted for this send) or, as without
   * a link, the PDF download link (ETP-6209: the MCP reports what was actually sent, never what the
   * flag would suggest — minting can still return nothing, e.g. with no app base URL).</p>
   */
  @Override
  public JSONObject deliveredFacts(EmailSendContext context) {
    if (!portalDocumentKind().isPresent() || context == null) {
      return null;
    }
    try {
      return new JSONObject().put(DocumentSendPortalLink.FACT_PORTAL_LINK,
          context.getProviderRequest() != null
              && context.getProviderRequest().getSendCorrelationId() != null);
    } catch (JSONException e) {
      return null;
    }
  }

  /**
   * The portal link service this contract mints and confirms links with. Overridable so a unit
   * test can exercise the send without the DAL.
   *
   * @return the service
   */
  protected PortalLinkService portalLinkService() {
    return PortalLinkServiceHolder.INSTANCE;
  }

  /** Lazy holder: a contract never sending a portal link never builds the service. */
  private static final class PortalLinkServiceHolder {
    private static final PortalLinkService INSTANCE = new PortalLinkService();
  }

  /**
   * {@inheritDoc}
   *
   * <p>Confirms the portal link this email carried (ETP-6209): only now, with the email gone, does
   * the link start its lifetime. A send that was throttled, refused as duplicate or failed never
   * reaches here, so its link stays pending and never works.</p>
   */
  @Override
  public void onDelivered(EmailSendContext context, String sendLogId) {
    String linkId = context == null || context.getProviderRequest() == null ? null
        : context.getProviderRequest().getSendCorrelationId();
    if (linkId == null || !portalDocumentKind().isPresent()) {
      return;
    }
    EmailRecipientSet recipients = context.getRecipientSet();
    portalLinkService().confirm(linkId, sendLogId,
        recipients == null ? 0 : recipients.totalCount());
  }

  // Private composition step; grouping these into a holder would only move the list elsewhere.
  @SuppressWarnings("java:S107")
  private JSONObject buildTemplateData(EmailDocumentRecord document, String downloadLink,
      DocumentSendPortalLink.CallToAction cta, String language, Optional<EmailMessageEdits> messageEdits, String replyTo,
      Optional<String> extraParagraphHtml)
      throws JSONException {
    JSONObject data = new JSONObject();
    // Kept beside the rendered content: the gateway logs these for traceability, and they cost
    // nothing now that the copy no longer depends on them.
    data.put("name", StringUtils.defaultIfBlank(document.getRecipientName(), "Customer"));
    data.put("document_type", documentType);
    data.put("document_number", document.getDocumentNumber());
    if (documentNumberAlias != null) {
      data.put(documentNumberAlias, document.getDocumentNumber());
    }
    if (includeAmount) {
      data.put("amount", document.getAmount());
    }
    data.put("download_link", downloadLink);
    data.put(FIELD_SUBJECT, resolveSubject(document, language, messageEdits));
    data.put(FIELD_BODY, EmailLayout.render(buildContent(document, cta, language,
        messageEdits, replyTo, extraParagraphHtml)));
    return data;
  }

  /**
   * Composes the document email from shared layout blocks.
   *
   * <p>An operator-authored message replaces only the introductory paragraph. The call to action
   * and its link fallback are always appended after it, because the whole point of the email is
   * the document and an operator rewriting the greeting must not be able to remove it (ETP-4717,
   * reopened). The button is the download link, or the customer portal when the email carries a
   * portal link (ETP-6209 Part B).</p>
   */
  private EmailContent buildContent(EmailDocumentRecord document, DocumentSendPortalLink.CallToAction cta,
      String language, Optional<EmailMessageEdits> messageEdits, String replyTo,
      Optional<String> extraParagraphHtml) {
    // ETP-6209 QA CP-48 — an email that carries a portal link uses the card design of the portal
    // decision confirmations (logo, card with the document's data, the portal button, the footer).
    // Branches only on whether a link was minted, never on which contract this is; without a link
    // the letter below is unchanged.
    PortalLinkService.MintedLink portalLink = cta.getPortalLink();
    EmailContent.Builder content = portalLink == null ? EmailContent.builder()
        : DocumentSendPortalLink.cardBuilder(portalLink, EmailMessages.get("document.card.title",
            language, documentTypeLabel(document, language), document.getDocumentNumber()),
            language);
    // toHtmlBody() has already escaped the operator's text and turned newlines into <br>.
    String override = messageEdits.map(EmailMessageEdits::toHtmlBody).orElse(null);
    if (override != null) {
      // ETP-5003 — the operator's text now carries its own greeting, because the send modal shows
      // it in the message box so they can read and edit how the customer is addressed. Composing a
      // second greeting here would print it twice.
      content.paragraphHtml(override);
    } else {
      // Emphasis lives in the catalog as **markers**, the same syntax the operator sees and edits
      // in the send modal, so both paths render bold through one mechanism. Values are escaped
      // before interpolation; applyBold runs over the assembled string afterwards.
      String recipientName = StringUtils.trimToNull(document.getRecipientName());
      if (recipientName != null) {
        content.greetingHtml(EmailEscape.applyBold(EmailMessages.get("document.greeting", language,
            EmailEscape.escapeHtml(recipientName))));
      }
      content.paragraphHtml(EmailEscape.applyBold(EmailMessages.get(
          DocumentSendCopy.bodyKey(name, language), language,
          EmailEscape.escapeHtml(documentTypeLabel(document, language)),
          EmailEscape.escapeHtml(document.getDocumentNumber()))));
    }
    // After the body, before the summary block: the extra copy is context about the document, so it
    // reads with the sentence above it rather than after the facts table.
    extraParagraphHtml.ifPresent(content::paragraphHtml);
    if (portalLink == null) {
      appendDetails(content, document, language);
    } else {
      DocumentSendPortalLink.appendCardSummary(content, portalLink, document, language);
      content.ctaNote(DocumentSendPortalLink.ctaNote(portalLink, language));
    }
    content.cta(cta.getLabel(), cta.getUrl())
        .linkFallbackText(EmailMessages.get("link.fallback", language));
    // A document email is the one place where answering reaches a person, so it closes by saying
    // so instead of with the generic team signature. Only when there is genuinely an address to
    // answer: with no Reply-To resolved the reply would land on the unattended noreply@ mailbox,
    // and inviting someone to write there is worse than not inviting them at all.
    if (StringUtils.isNotBlank(replyTo)) {
      content.note(EmailMessages.get("document.replyNote", language));
    } else {
      content.signature(EmailMessages.get("signature", language));
    }
    // ETP-6209 — the «Creado con etendo.ai» footer goes only on an email that reaches the customer
    // through the portal. No portal link (flag off, or a contract with no portal kind): no footer,
    // so those emails are byte-identical to before.
    if (cta.isPortal()) {
      content.footer(EmailFooter.etendo(EmailFooter.Piece.DOCUMENT_SEND, language));
    }
    return content.build();
  }

  /**
   * Appends the summary block: the document number first, then whatever rows the resolver decided
   * this document type is worth summarising.
   *
   * <p>The block is skipped entirely when the resolver contributed no rows — a table whose only
   * line repeats the number already stated in the sentence above it is noise, not a summary. That
   * is also how a document type opts out: it contributes nothing.</p>
   *
   * <p>It renders on every send, including one where the operator wrote their own message: these
   * are facts about the record, not part of the copy.</p>
   */
  private void appendDetails(EmailContent.Builder content, EmailDocumentRecord document,
      String language) {
    List<EmailDocumentDetail> details = document.getDetails();
    if (details.isEmpty()) {
      return;
    }
    content.detail(documentTypeLabel(document, language), document.getDocumentNumber());
    for (EmailDocumentDetail detail : details) {
      content.detail(EmailMessages.get(detail.getLabelKey(), language),
          detail.isDate() ? EmailDates.format(detail.getDate(), language) : detail.getText());
    }
  }

  private String resolveSubject(EmailDocumentRecord document, String language,
      Optional<EmailMessageEdits> messageEdits) {
    String override = messageEdits.map(EmailMessageEdits::getSubject).orElse(null);
    return override != null ? override : buildSubject(document, language);
  }

  /**
   * Human-facing label of the document type, read from the message catalog under the contract's own
   * name.
   *
   * <p>It used to be a fixed Spanish string overridden by each subclass, which is how the subject
   * the send modal displays and the subject actually delivered came to disagree under
   * {@code en_US}.</p>
   *
   * <p>A document whose resolver reports a type variant reads {@code <contract>.documentType.
   * <variant>} first (a credit note sent through the sales invoice contract is a "Factura
   * rectificativa", ETP-6209 QA): declared by the resolver and the catalog, never branched on
   * here.</p>
   *
   * @param document the resolved document, for its type variant; may be {@code null}
   * @param language the recipient language
   * @return the localized document type label
   */
  protected String documentTypeLabel(EmailDocumentRecord document, String language) {
    String variant = document == null ? null : document.getDocumentTypeVariant();
    String own = variant == null ? null
        : EmailMessages.getOptional(name + ".documentType." + variant, language);
    if (own != null) {
      return own;
    }
    // Falls back to the type the contract was constructed with rather than emitting the raw key:
    // a contract added without its catalog entry would otherwise put "foo-send.documentType" in
    // the subject line of a customer's email.
    return StringUtils.defaultIfBlank(
        EmailMessages.getOptional(name + ".documentType", language), documentType);
  }

  /**
   * Builds the default subject, deliberately mirroring the shape the send modal displays
   * ({@code {documentType} #{documentNo} — {businessPartner}}): the modal posts its own derived
   * subject back as the override, so the two must agree.
   */
  private String buildSubject(EmailDocumentRecord document, String language) {
    String label = documentTypeLabel(document, language);
    String recipientName = StringUtils.trimToNull(document.getRecipientName());
    return recipientName == null
        ? EmailMessages.get("document.subject", language, label, document.getDocumentNumber())
        : EmailMessages.get("document.subject.withRecipient", language, label,
            document.getDocumentNumber(), recipientName);
  }


  private Optional<String> resolveDownloadLink(EmailContractCommand command,
      EmailDocumentRecord document) {
    String configuredLink = document.getDownloadLink();
    if (EmailContractCommandSupport.isHttpUrl(configuredLink)) {
      return Optional.of(configuredLink);
    }
    String recordId = EmailContractCommandSupport.text(command,
        EmailContractCommandSupport.FIELD_RECORD_ID);
    String documentRecordId = EmailContractCommandSupport.firstNonBlank(
        document == null ? null : document.getRecordId(), recordId);
    // The download-link key is per record, not per send: it never depends on the recipient-set
    // hash, so every link minted for one document carries the same key. Each send attempt still
    // mints a new share link (ETP-5035), also one that ends up not sent (duplicate, throttled,
    // suppressed); the link a recipient got is the download_link of its send log row.
    String downloadTokenKey = EmailContractCommandSupport.idempotencyKey(name,
        document.getClientId(), documentRecordId);
    if (StringUtils.isAnyBlank(documentRecordId, document.getClientId(), downloadTokenKey)) {
      return Optional.empty();
    }
    return DocumentDownloadTokenService.createDownloadLink(name, StringUtils.removeEnd(name, CONTRACT_NAME_SUFFIX), documentRecordId,
        document.getClientId(), downloadTokenKey);
  }

  /**
   * Server-derived send idempotency key: {@code {contract}:{tenant}:{record}:send:v1:
   * {recipientSetHash}}, with {@code :{contentHash}} appended only when the operator authored the
   * copy. The caller-supplied idempotency key is ignored for document sends.
   * <p>
   * The content hash matters: without it, correcting the message and re-sending to the same
   * recipients produces the same key as the previous send and is answered {@code DUPLICATE}, so the
   * corrected email is never delivered. It is appended conditionally so untouched sends keep
   * exactly the key they had before ETP-4717.
   */
  private String resolveSendIdempotencyKey(String tenantId, String recordId,
      EmailRecipientSet finalRecipients, Optional<EmailMessageEdits> messageEdits) {
    String normalizedTenant = StringUtils.defaultIfBlank(tenantId, "global");
    String key = name + ":" + normalizedTenant + ":" + recordId + ":send:"
        + EmailContractCommandSupport.VERSION + ":" + finalRecipients.recipientSetHash();
    return messageEdits.isPresent() ? key + ":" + messageEdits.get().contentHash() : key;
  }

  private Optional<EmailDocumentRecord> resolveDocument(EmailContractCommand command) {
    if (documentResolver == null) {
      return Optional.empty();
    }
    return documentResolver.resolve(EmailContractCommandSupport.text(command,
        EmailContractCommandSupport.FIELD_RECORD_ID));
  }
}
