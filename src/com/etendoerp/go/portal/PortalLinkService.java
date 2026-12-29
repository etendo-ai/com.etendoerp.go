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

package com.etendoerp.go.portal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.core.SessionHandler;
import org.openbravo.dal.service.OBDal;
import org.openbravo.erpCommon.utility.SequenceIdData;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.businesspartner.BusinessPartner;
import org.openbravo.model.common.enterprise.Organization;

import com.etendoerp.go.payment.SystemContext;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.email.EmailContractCommandSupport;
import com.etendoerp.go.schemaforge.email.TransactionalEmailService;

/**
 * Owns the lifecycle of a customer portal link (ETP-6209): one link per document email, valid for
 * a fixed time after it was sent, renewed by email when it is opened after it expired.
 *
 * <h2>Lifecycle</h2>
 * <ol>
 *   <li><b>Mint, pending.</b> {@link #mintForSend} runs while the document email is being built
 *       and inserts a row with {@code SENT_AT} null. Its token goes into that email only.</li>
 *   <li><b>Confirm.</b> {@link #confirm} runs only when the email service reports the email left
 *       ({@code EmailContract#onDelivered}). It stamps {@code SENT_AT} and {@code EXPIRES_AT}. A
 *       throttled, duplicate, suppressed or failed send never confirms, so its row stays pending —
 *       invalid forever, and absent from the "sent with link" KPI.</li>
 *   <li><b>Use.</b> {@link #validate} answers valid, expired, unavailable (the customer is
 *       blocked, inactive, or the issuing company's plan expired — decision D-1) or invalid.</li>
 *   <li><b>Renew.</b> {@link #renew} emails a new link to the expired link's own To and CC, never
 *       to whoever opened it — and only to those of them that are still the customer's email or
 *       an active contact person's ({@link PortalRenewalRecipients}). A link sent to nobody of the
 *       customer's is never renewed: it lives its normal lifetime and then stays expired.</li>
 * </ol>
 *
 * <p><b>The {@code bp-portal-link} gate is checked inside {@link #mintForSend}, before anything
 * is written</b>, exactly as the MVP did: minting a row while the gate is closed is the failure
 * mode that would leak the feature early. A renewal is not gated: it only replaces a link that the
 * gate already let out.
 *
 * <p><b>Older links are never touched.</b> Minting only inserts; a new send does not invalidate any
 * earlier link (story item 3).
 */
public class PortalLinkService {

  /** The email contract that carries a renewed link. */
  public static final String RENEWAL_CONTRACT = "portal-link-renewal";
  /** Command field carrying the expired link a renewal replaces. */
  public static final String FIELD_LINK_ID = "linkId";

  /** Status of a portal link as seen by whoever holds its token. */
  public enum State {
    /** Unknown, pending, deactivated, malformed or absent — indistinguishable by design. */
    INVALID,
    /** Sent, within its lifetime, and the customer is not blocked. */
    VALID,
    /** Sent and past its lifetime. */
    EXPIRED,
    /** Within its lifetime, but the customer is blocked/inactive or the plan expired. */
    UNAVAILABLE
  }

  /**
   * What a renewal attempt did.
   *
   * <p>The {@code *_PARTIAL} values are their plain counterparts when some of the expired link's
   * recipients are no longer the customer's own addresses and were left out
   * ({@link PortalRenewalRecipients#isPartial()}); use {@link #isRenewed()},
   * {@link #isRecentlySent()} and {@link #isPartial()} rather than comparing values one by one.
   */
  public enum RenewalOutcome {
    /** Unknown or unusable token: the same answer as an invalid link. */
    INVALID,
    /** The link has not expired: nothing was sent. */
    NOT_EXPIRED,
    /** A new link was emailed. */
    SENT,
    /** A new link was emailed, to the customer's own addresses among the link's recipients only. */
    SENT_PARTIAL,
    /** A new link was emailed recently (cool-down, daily limit, or the email service's own). */
    RECENTLY_SENT,
    /** As {@link #RECENTLY_SENT}, and some of the link's recipients do not qualify for it. */
    RECENTLY_SENT_PARTIAL,
    /** The customer is blocked or inactive, or the issuing company's plan expired. */
    UNAVAILABLE,
    /**
     * None of the link's recipients is the customer's email or one of its active contact persons':
     * the link is never renewed, nothing was sent (see {@link PortalRenewalRecipients}).
     */
    NOT_RENEWABLE,
    /** The email could not be sent; worth retrying. */
    FAILED;

    /** @return {@code true} when a new link went out now or recently */
    public boolean isRenewed() {
      return this == SENT || this == SENT_PARTIAL || isRecentlySent();
    }

    /** @return {@code true} when nothing was sent now because one went out recently */
    public boolean isRecentlySent() {
      return this == RECENTLY_SENT || this == RECENTLY_SENT_PARTIAL;
    }

    /** @return {@code true} when some of the link's recipients were left out of the renewal */
    public boolean isPartial() {
      return this == SENT_PARTIAL || this == RECENTLY_SENT_PARTIAL;
    }

    static RenewalOutcome sent(boolean partial) {
      return partial ? SENT_PARTIAL : SENT;
    }

    static RenewalOutcome recentlySent(boolean partial) {
      return partial ? RECENTLY_SENT_PARTIAL : RECENTLY_SENT;
    }
  }

  /** A link minted for an email: its row id and the absolute URL to put in the email. */
  public static final class MintedLink {
    private final String id;
    private final String url;
    private final Duration validity;
    private final String clientId;
    private final String clientName;
    private final String organizationId;

    MintedLink(String id, String url, Duration validity) {
      this(id, url, validity, null, null, null);
    }

    MintedLink(String id, String url, Duration validity, String clientId, String clientName,
        String organizationId) {
      this.id = id;
      this.url = url;
      this.validity = validity;
      this.clientId = clientId;
      this.clientName = clientName;
      this.organizationId = organizationId;
    }

    /** @return the issuing tenant ({@code AD_Client_ID}), for the email's issuer block */
    public String getClientId() {
      return clientId;
    }

    /** @return the issuing tenant's name, the company the email's card names */
    public String getClientName() {
      return clientName;
    }

    /** @return the document's organization, whose logo the email's card shows */
    public String getOrganizationId() {
      return organizationId;
    }

    public String getId() {
      return id;
    }

    public String getUrl() {
      return url;
    }

    /**
     * @return how long the link will be valid once sent, for the sentence that states it
     */
    public Duration getValidity() {
      return validity;
    }
  }

  /** The outcome of validating a token: its state and, when known, its link. */
  public static final class Validation {
    private final State state;
    private final PortalLink link;

    Validation(State state, PortalLink link) {
      this.state = state;
      this.link = link;
    }

    public State getState() {
      return state;
    }

    /**
     * @return the link, present for every state but {@link State#INVALID}
     */
    public Optional<PortalLink> getLink() {
      return Optional.ofNullable(link);
    }

    /**
     * @return the session, present only for {@link State#VALID}
     */
    public Optional<PortalSession> getSession() {
      return state == State.VALID ? Optional.of(new PortalSession(link)) : Optional.empty();
    }
  }

  private static final Logger log = LogManager.getLogger(PortalLinkService.class);

  private static final String STATUS_PATH_RESPONSE = "response";
  private static final String STATUS_PATH_DATA = "data";
  private static final String STATUS_FIELD = "status";
  private static final String ERROR_COOLDOWN = "COOLDOWN";
  private static final String ERROR_DAILY_LIMIT = "DAILY_LIMIT";
  private static final String ERROR_SEND_FAILED = "SEND_FAILED";
  /** Renewal refused: no recipient of the link is the customer's email or a contact person's. */
  static final String ERROR_RECIPIENT_NOT_CONTACT = "RECIPIENT_NOT_CONTACT";
  private static final Duration ONE_DAY = Duration.ofDays(1);
  /** The System role, whose context already bypasses DAL's client/organization write check. */
  private static final String SYSTEM_ROLE_ID = "0";
  /** {@link SystemContext} operation names, used only in its error logs. */
  private static final String STAMP_USED_OPERATION = "the portal link usage stamp";
  private static final String DEACTIVATE_RENEWALS_OPERATION =
      "the deactivation of failed portal link renewals";

  private final PortalAccessChecks accessChecks;
  private final Function<PortalLink, String> renewalSender;
  private final Clock clock;

  /** The service on the portal's own access checks, renewal email and the system clock. */
  public PortalLinkService() {
    this(new PortalAccessChecks(), PortalLinkService::sendRenewalEmail, Clock.systemUTC());
  }

  PortalLinkService(PortalAccessChecks accessChecks, Function<PortalLink, String> renewalSender,
      Clock clock) {
    this.accessChecks = accessChecks;
    this.renewalSender = renewalSender;
    this.clock = clock;
  }

  /**
   * Mints the pending link a document email will carry.
   *
   * <p>Never fails the send: a closed gate, an unconfigured app base URL, an unresolvable document
   * or any error all mean "no link", never "no email". The document is the point of the email; the
   * link is an addition to it.
   *
   * @param kind the document kind declared by the sending contract
   * @param recordId the document
   * @param recipientsTo every To address of the email
   * @param recipientsCc every CC address of the email
   * @param language the email's language
   * @param contractName the sending contract
   * @return the minted link, or empty when no link goes out
   */
  public Optional<MintedLink> mintForSend(PortalDocumentKind kind, String recordId,
      List<String> recipientsTo, List<String> recipientsCc, String language,
      String contractName) {
    if (kind == null || StringUtils.isBlank(recordId) || recipientsTo == null
        || recipientsTo.isEmpty()) {
      return Optional.empty();
    }
    // The bp-portal-link flag, evaluated for the sending account, is the only gate.
    if (!PortalLinkPolicy.isLinkEnabled()) {
      return Optional.empty();
    }
    OBContext.setAdminMode(true);
    try {
      Optional<PortalDocumentKind.Owner> owner = kind.resolveOwner(recordId);
      if (!owner.isPresent()) {
        return Optional.empty();
      }
      PortalLinkDal.NewLink link = new PortalLinkDal.NewLink();
      link.id = SequenceIdData.getUUID();
      link.client = owner.get().getClient();
      link.organization = owner.get().getOrganization();
      link.businessPartner = owner.get().getBusinessPartner();
      link.kind = kind;
      link.recordId = recordId;
      link.origin = PortalLink.ORIGIN_SEND;
      link.rootLinkId = link.id;
      link.contractName = contractName;
      link.recipientsTo = recipientsTo;
      link.recipientsCc = recipientsCc;
      link.language = StringUtils.defaultIfBlank(language, "es_ES");
      return insert(link);
    } catch (RuntimeException e) {
      log.error("Could not mint a portal link for {} {}", kind, recordId, e);
      return Optional.empty();
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * Mints the pending link a renewal email will carry: same document, Business Partner and
   * language as the expired link, chained to it, recorded with the recipients the renewal email
   * actually goes to — the expired link's To and CC filtered by {@link #renewalRecipients}, so a
   * renewed link is itself renewed to the same people.
   *
   * @param expiredLinkId the link that was opened after it expired
   * @return the minted link, or empty when the expired link cannot be read or none of its
   *     recipients qualifies
   */
  public Optional<MintedLink> mintRenewal(String expiredLinkId) {
    OBContext.setAdminMode(true);
    try {
      Optional<PortalLink> expired = findLink(expiredLinkId);
      if (!expired.isPresent() || expired.get().getDocumentKind() == null) {
        return Optional.empty();
      }
      PortalLink source = expired.get();
      PortalRenewalRecipients recipients = renewalRecipients(source);
      if (recipients.isEmpty()) {
        return Optional.empty();
      }
      PortalLinkDal.NewLink link = new PortalLinkDal.NewLink();
      link.id = SequenceIdData.getUUID();
      link.client = OBDal.getInstance().get(Client.class, source.getClientId());
      link.organization = OBDal.getInstance().get(Organization.class, source.getOrganizationId());
      link.businessPartner = OBDal.getInstance()
          .get(BusinessPartner.class, source.getBusinessPartnerId());
      link.kind = source.getDocumentKind();
      link.recordId = source.getRecordId();
      link.origin = PortalLink.ORIGIN_RENEWAL;
      link.parentLinkId = source.getId();
      link.rootLinkId = source.getRootLinkId();
      link.contractName = RENEWAL_CONTRACT;
      link.recipientsTo = recipients.getTo();
      link.recipientsCc = recipients.getCc();
      link.language = source.getLanguage();
      return insert(link);
    } catch (RuntimeException e) {
      log.error("Could not mint the renewal of portal link {}", expiredLinkId, e);
      return Optional.empty();
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * Confirms that a pending link's email left, which starts its lifetime, and records the KPI.
   *
   * <p>Called from {@code EmailContract#onDelivered}, i.e. only for a {@code SENT} outcome, after
   * the send's history and audit rows are committed. Never throws into the email service: a failed
   * confirmation leaves the link pending (the customer then sees "invalid") and is logged — the
   * email itself was delivered and must be reported so. A failed write is rolled back on its own
   * ({@link #discardFailedWrite}), so it cannot make the rest of the request fail.
   *
   * <p><b>A successful confirmation is committed at once.</b> The customer already holds the email;
   * whether the link in it works must not depend on what the rest of the request does afterwards.
   * Committing here sweeps in nothing of the send's own, because both portal contracts carry an
   * idempotency key and the DAL safety store has already committed the send's history and audit
   * rows by the time {@code onDelivered} runs.
   *
   * @param linkId the pending link
   * @param sendLogId the {@code etgo_email_send_log} row of that send, may be {@code null}
   * @param recipientCount how many addresses received it
   */
  public void confirm(String linkId, String sendLogId, int recipientCount) {
    OBContext.setAdminMode(true);
    try {
      BaseOBObject row = PortalLinkDal.findById(linkId);
      if (row == null || row.get(PortalLinkDal.PROP_SENT_AT) != null) {
        return;
      }
      Instant now = clock.instant();
      PortalLinkDal.confirm(row, Date.from(now), Date.from(now.plus(PortalLinkConfig.ttl())),
          sendLogId);
      PortalLink link = PortalLinkDal.toLink(row);
      SessionHandler.getInstance().commitAndStart();
      if (PortalLink.ORIGIN_RENEWAL.equals(link.getOrigin())) {
        PortalUsageEvents.renewed(link);
      } else {
        PortalUsageEvents.sent(link, sendLogId, recipientCount);
        PortalKpiTelemetry.linkSent(link);
      }
      PortalKpiTelemetry.linkEmailSent(link);
    } catch (RuntimeException e) {
      log.error("Could not confirm portal link {} after its email was sent", linkId, e);
      discardFailedWrite();
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * Validates a presented token and, when valid, stamps the link as used.
   *
   * @param rawToken the token from the {@code X-Portal-Token} header or the URL path
   * @return the state; unknown, pending, deactivated and blank tokens are all {@link State#INVALID}
   */
  public Validation validate(String rawToken) {
    return validate(rawToken, null);
  }

  /**
   * Validates a presented token together with the tenant id of the URL it came from
   * ({@code /portal/{AD_Client_ID}/{token}}, ETP-6209 QA CP-43).
   *
   * <p>A client id that does not match the token's own client makes the token
   * {@link State#INVALID} — the exact answer of an unknown token, so the check reveals nothing
   * about which tenant a token belongs to. No client id (a link in the MVP shape) validates the
   * token alone.
   *
   * @param rawToken the token from the {@code X-Portal-Token} header or the URL path
   * @param presentedClientId the tenant id the caller presented, or {@code null}
   * @return the state
   */
  public Validation validate(String rawToken, String presentedClientId) {
    // S1: in admin mode on its own, like mintForSend, so it never depends on the caller's mode.
    OBContext.setAdminMode(true);
    try {
      return validateInAdminMode(rawToken, presentedClientId);
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private Validation validateInAdminMode(String rawToken, String presentedClientId) {
    Optional<PortalLink> sent = findSentLink(rawToken, presentedClientId);
    if (!sent.isPresent()) {
      return new Validation(State.INVALID, null);
    }
    PortalLink link = sent.get();
    if (link.isExpiredAt(clock.instant())) {
      return new Validation(State.EXPIRED, link);
    }
    if (accessChecks.blockReasonOrClosed(link.getClientId(), link.getBusinessPartnerId())
        .isPresent()) {
      return new Validation(State.UNAVAILABLE, link);
    }
    stampUsed(link.getId());
    return new Validation(State.VALID, link);
  }

  /**
   * Stamps {@code FIRST_USED} / {@code LAST_USED} of a link that has just validated.
   *
   * <p><b>Written as System</b> ({@link #writeAsSystem}), never as whatever context the request
   * arrived with. A portal request normally has none, but a browser that also holds an Etendo
   * session sends its cookie, and {@code DalRequestFilter} then installs that session's context:
   * a role of another tenant, or of the same tenant without access to this table. Admin mode alone
   * does not help — {@code setAdminMode(true)} keeps the client/organization write check, which
   * then rejects the link's row (ETP-6732) and marks the request for rollback. System is the
   * portal's own identity for every write it makes (see {@link PortalDecisionService}); the row's
   * tenant is the validated link's, so nothing is widened.
   *
   * <p>A usage stamp is bookkeeping: a failure never turns a valid link into an error. It is
   * discarded at once ({@link #discardFailedWrite}): otherwise the row stays dirty and the next
   * commit of the request (the KPI session's) flushes it and fails again, and a database error
   * would leave the transaction aborted for every read that follows. The rollback flag is put back
   * as it was, so a failed stamp cannot doom the rest of the request either.
   */
  private void stampUsed(String linkId) {
    SessionHandler handler = SessionHandler.getInstance();
    boolean markedForRollback = handler.getDoRollback();
    try {
      writeAsSystem(STAMP_USED_OPERATION, () -> {
        BaseOBObject row = PortalLinkDal.findById(linkId);
        if (row != null) {
          PortalLinkDal.touchUsed(row, Date.from(clock.instant()));
        }
        return null;
      });
    } catch (RuntimeException e) {
      log.error("Could not stamp portal link {} as used", linkId, e);
      discardFailedWrite();
      handler.setDoRollback(markedForRollback);
    }
  }

  /**
   * Resolves the sent, active link a token belongs to, whatever its expiry — for the branding a
   * page shows even on an expired link (the tenant's name and logo).
   *
   * @param rawToken the presented token
   * @return the link, or empty for anything {@link #validate} calls invalid
   */
  public Optional<PortalLink> findSentLink(String rawToken) {
    return findSentLink(rawToken, null);
  }

  /**
   * As {@link #findSentLink(String)}, and empty as well when a presented tenant id does not match
   * the link's client (see {@link #validate(String, String)}).
   *
   * @param rawToken the presented token
   * @param presentedClientId the tenant id of the URL, or {@code null}
   * @return the link, or empty
   */
  public Optional<PortalLink> findSentLink(String rawToken, String presentedClientId) {
    return findUsableLink(rawToken)
        .filter(link -> PortalLinkPolicy.clientMatches(presentedClientId, link.getClientId()));
  }

  private Optional<PortalLink> findUsableLink(String rawToken) {
    String tokenHash = PortalTokens.hash(rawToken);
    if (tokenHash == null) {
      return Optional.empty();
    }
    OBContext.setAdminMode(true);
    try {
      BaseOBObject row = PortalLinkDal.findByTokenHash(tokenHash);
      if (row == null) {
        return Optional.empty();
      }
      PortalLink link = PortalLinkDal.toLink(row);
      boolean usable = link.isActive() && link.isSent() && link.getDocumentKind() != null
          && link.getClientId() != null && link.getBusinessPartnerId() != null;
      return usable ? Optional.of(link) : Optional.empty();
    } catch (RuntimeException e) {
      // Never says why. A lookup that fails for an infrastructure reason must look exactly like
      // an unknown token to whoever is holding it.
      log.error("Portal token lookup failed", e);
      return Optional.empty();
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * Reads a link by id, sent or not, active or not.
   *
   * @param linkId the row id
   * @return the link, or empty
   */
  public Optional<PortalLink> findLink(String linkId) {
    BaseOBObject row = PortalLinkDal.findById(linkId);
    return row == null ? Optional.empty() : Optional.of(PortalLinkDal.toLink(row));
  }

  /**
   * Emails a new link for an expired one, to those of the expired link's own To and CC that are
   * the customer's own addresses.
   *
   * <p>In order: the token must name a sent link; the customer must not be blocked or inactive and
   * the issuing company's plan must be current (story item 5) — checked before expiry, so a closed
   * customer is told "unavailable" whatever the link's age; the link must have expired; at least
   * one of its recipients must be, now, the customer's email or an active contact person's
   * ({@link PortalRenewalRecipients}) — otherwise {@link RenewalOutcome#NOT_RENEWABLE}, checked
   * before the row lock since nothing will be sent; the per-link cool-down (15 minutes by default,
   * decided by the PO) and the optional per-Business-Partner daily ceiling (off by default) must
   * allow it. Each refusal is recorded as a {@code portal.link.renewed} error event with its
   * reason ({@code RECIPIENT_NOT_CONTACT} for a link sent to nobody of the customer's).
   *
   * <p><b>Partial renewals.</b> When only some recipients qualify, the new link goes to those only
   * and the outcome is {@link RenewalOutcome#SENT_PARTIAL} (or
   * {@link RenewalOutcome#RECENTLY_SENT_PARTIAL}), so the portal can say the new link went to the
   * customer's registered addresses. The same filter is applied again, against the same data,
   * when the renewal email resolves its recipients and when its link is minted
   * ({@link #renewalRecipients}): the email contract never takes recipients from its command.
   *
   * <p><b>The cool-down holds across concurrent requests and across nodes.</b> The expired link's
   * row is locked ({@code SELECT … FOR UPDATE}) before the limits are read, so a second open of the
   * same link waits until the first one's transaction commits. The first commit happens inside the
   * send (the safety store commits a successful send together with the pending renewal row), so the
   * waiting request then counts that renewal — pending rows included, by {@code CREATED} — and
   * answers "recently sent". A renewal whose email did not leave deactivates its pending row before
   * its transaction ends, so a failed attempt never blocks the next one.
   *
   * <p><b>The row lock is held across the provider call</b> (review W-b, chosen over a
   * {@code lock_timeout}): from {@code lockForRenewal} until the send's own commit, which comes
   * after the email provider answered. A second open of the same expired link therefore waits at
   * most one provider round trip — bounded by the provider adapter's own HTTP timeout — and then
   * answers "recently sent". Only that one link's row is locked, and only renewals take it, so no
   * other portal request or document send ever waits on it. A {@code lock_timeout} was not chosen
   * because the waiting request would fail with an error instead of the correct answer.
   *
   * @param rawToken the expired token the customer opened
   * @return what happened
   */
  public RenewalOutcome renew(String rawToken) {
    return renew(rawToken, null);
  }

  /**
   * As {@link #renew(String)}, with the tenant id of the URL: a mismatch is
   * {@link RenewalOutcome#INVALID}, like an unknown token (see {@link #validate(String, String)}).
   *
   * @param rawToken the expired token the customer opened
   * @param presentedClientId the tenant id of the URL, or {@code null}
   * @return what happened
   */
  public RenewalOutcome renew(String rawToken, String presentedClientId) {
    OBContext.setAdminMode(true);
    try {
      return renewInAdminMode(rawToken, presentedClientId);
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private RenewalOutcome renewInAdminMode(String rawToken, String presentedClientId) {
    Optional<PortalLink> sent = findSentLink(rawToken, presentedClientId);
    if (!sent.isPresent()) {
      return RenewalOutcome.INVALID;
    }
    PortalLink expired = sent.get();
    Optional<RenewalOutcome> closed = closedOrNotExpired(expired);
    if (closed.isPresent()) {
      return closed.get();
    }
    // Checked before the lock: nothing will be sent, so there is nothing to serialize.
    PortalRenewalRecipients recipients = renewalRecipients(expired);
    if (recipients.isEmpty()) {
      log.info("Portal link {} was not renewed: no recipient is the customer's", expired.getId());
      PortalUsageEvents.renewalRefused(expired, ERROR_RECIPIENT_NOT_CONTACT);
      return RenewalOutcome.NOT_RENEWABLE;
    }
    boolean partial = recipients.isPartial();
    // Held until this request's transaction commits; see the method javadoc.
    PortalLinkDal.lockForRenewal(expired.getId());
    Optional<String> limited = limitReached(expired, clock.instant());
    if (limited.isPresent()) {
      PortalUsageEvents.renewalRefused(expired, limited.get());
      return RenewalOutcome.recentlySent(partial);
    }
    return sendRenewal(expired, partial);
  }

  /**
   * The first two refusals, in order: blocked or closed customer (whatever the link's age), then
   * a link that has not expired.
   */
  private Optional<RenewalOutcome> closedOrNotExpired(PortalLink expired) {
    Optional<String> blocked = accessChecks.blockReasonOrClosed(expired.getClientId(),
        expired.getBusinessPartnerId());
    if (blocked.isPresent()) {
      log.info("Portal link {} was not renewed: {}", expired.getId(), blocked.get());
      PortalUsageEvents.renewalRefused(expired, blocked.get());
      return Optional.of(RenewalOutcome.UNAVAILABLE);
    }
    if (!expired.isExpiredAt(clock.instant())) {
      return Optional.of(RenewalOutcome.NOT_EXPIRED);
    }
    return Optional.empty();
  }

  private RenewalOutcome sendRenewal(PortalLink expired, boolean partial) {
    String status = renewalSender.apply(expired);
    if (TransactionalEmailService.STATUS_SENT.equals(status)) {
      return RenewalOutcome.sent(partial);
    }
    // The email did not leave: its pending row must not count against the cool-down. Written as
    // System, like the usage stamp (see stampUsed): this runs back in the request's own context.
    writeAsSystem(DEACTIVATE_RENEWALS_OPERATION, () -> {
      PortalLinkDal.deactivatePendingRenewalsOf(expired.getId());
      return null;
    });
    if (TransactionalEmailService.STATUS_DUPLICATE.equals(status)
        || TransactionalEmailService.STATUS_THROTTLED.equals(status)) {
      PortalUsageEvents.renewalRefused(expired, status);
      return RenewalOutcome.recentlySent(partial);
    }
    log.warn("Renewal email for portal link {} was not sent: {}", expired.getId(), status);
    PortalUsageEvents.renewalRefused(expired, ERROR_SEND_FAILED);
    return RenewalOutcome.FAILED;
  }

  /**
   * Who a renewal of this link may go to: its To and CC filtered by the customer's current email
   * and its active contact persons' emails ({@link PortalRenewalRecipients}). Read from the
   * database on every call, so it always reflects the data as it is now.
   *
   * <p>Used by {@link #renew} to decide, by {@link #mintRenewal} to record the new link's
   * recipients and by the {@code portal-link-renewal} email contract to address the email — the
   * one filter for all three.
   *
   * @param link the expired link
   * @return the recipients a renewal may go to; {@link PortalRenewalRecipients#isEmpty()} when the
   *     link is not renewable
   */
  public PortalRenewalRecipients renewalRecipients(PortalLink link) {
    OBContext.setAdminMode(true);
    try {
      return PortalRenewalRecipients.of(link,
          PortalLinkDal.findCustomerEmails(link.getClientId(), link.getBusinessPartnerId()));
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * Runs a DAL write of a portal request as System — the one rule for every such write (ETP-6732,
   * see {@link #stampUsed}). When the current context already bypasses the client/organization
   * write check (the shared admin context of a session-less request, or the System role) the
   * write runs as it is, sparing the build of a System context. Any other context — a real
   * session's, or none at all, which DAL could not write with — is switched, through
   * {@link SystemContext}.
   *
   * @param operation a short description of the write, used only in error logs
   * @param write the write
   * @param <T> its result type
   * @return whatever the write returned
   */
  static <T> T writeAsSystem(String operation, Supplier<T> write) {
    return bypassesWriteCheck(OBContext.getOBContext()) ? write.get()
        : SystemContext.call(operation, write);
  }

  private static boolean bypassesWriteCheck(OBContext context) {
    return context != null && (context.isAdminContext()
        || (context.getRole() != null && SYSTEM_ROLE_ID.equals(context.getRole().getId())));
  }

  /**
   * Rolls back a failed link write — a confirmation or a usage stamp — and closes the session; the
   * next DAL call opens a fresh session and transaction. A database-level failure has aborted the
   * PostgreSQL transaction, so clearing the session alone would leave every later statement
   * failing.
   *
   * <p><b>A confirmation: only safe because both portal contracts ({@code *-send} documents and
   * {@code portal-link-renewal}) carry an idempotency key:</b> the DAL safety store has therefore
   * already committed the send's history and audit rows before {@code onDelivered} — and so this
   * method — runs, and the rollback reaches nothing of the send's own. The caller holds no DAL
   * entity it reads afterwards: the email service only writes its response.
   *
   * <p><b>A usage stamp: safe because {@link #validate} is the first DAL work of every portal
   * request that calls it</b> ({@code /me}, the data reads, the decision request, the etendo.ai
   * click; only a rate-limit check comes first): before it the request has only read, so the
   * rollback discards nothing but the stamp. The validated link is a plain {@link PortalLink}, not
   * a DAL entity, so nothing the caller holds is detached.
   */
  private static void discardFailedWrite() {
    try {
      OBDal.getInstance().rollbackAndClose();
    } catch (RuntimeException e) {
      log.error("Could not roll back the failed portal link write", e);
    }
  }

  private Optional<String> limitReached(PortalLink expired, Instant now) {
    Date cooldownStart = Date.from(now.minus(PortalLinkConfig.renewalCooldown()));
    if (PortalLinkDal.countRenewalsOf(expired.getId(), cooldownStart) > 0) {
      return Optional.of(ERROR_COOLDOWN);
    }
    long maxPerDay = PortalLinkConfig.renewalMaxPerDay();
    if (maxPerDay > 0 && PortalLinkDal.countRenewalsForBusinessPartner(
        expired.getClientId(), expired.getBusinessPartnerId(),
        Date.from(now.minus(ONE_DAY))) >= maxPerDay) {
      return Optional.of(ERROR_DAILY_LIMIT);
    }
    return Optional.empty();
  }

  private Optional<MintedLink> insert(PortalLinkDal.NewLink link) {
    String token = PortalTokens.newToken();
    // Built before the insert so a misconfigured environment never writes a row it has no link for.
    Optional<String> url = PortalLinkPolicy.buildLink(link.client.getId(), token);
    if (!url.isPresent()) {
      return Optional.empty();
    }
    link.tokenHash = PortalTokens.hash(token);
    PortalLinkDal.insertPending(link);
    log.info("Minted pending portal link {} ({}) for business partner {} of client {}", link.id,
        link.origin, link.businessPartner.getId(), link.client.getId());
    return Optional.of(new MintedLink(link.id, url.get(), PortalLinkConfig.ttl(),
        link.client.getId(), link.client.getName(),
        link.organization == null ? null : link.organization.getId()));
  }

  /**
   * Sends the renewal email through the one email service every contract uses.
   *
   * <p>As System — a portal request has no session — and inside {@link PortalRenewalScope}, the
   * marker the {@code portal-link-renewal} contract requires. The command names the tenant so the
   * service's throttles, audit and history row are the tenant's, and the document so the renewal
   * shows in the document's own email history.
   */
  private static String sendRenewalEmail(PortalLink expired) {
    JSONObject command = new JSONObject();
    try {
      command.put(FIELD_LINK_ID, expired.getId());
      command.put(EmailContractCommandSupport.FIELD_RECORD_ID, expired.getRecordId());
      command.put(EmailContractCommandSupport.FIELD_TENANT_ID, expired.getClientId());
      command.put(EmailContractCommandSupport.FIELD_LANGUAGE, expired.getLanguage());
    } catch (JSONException e) {
      throw new IllegalStateException("Could not build the portal renewal command", e);
    }
    return SystemContext.call("the portal link renewal",
        () -> PortalRenewalScope.call(() -> statusOf(
            new TransactionalEmailService().send(RENEWAL_CONTRACT, command))));
  }

  private static String statusOf(NeoResponse response) {
    if (response == null || response.getBody() == null) {
      return null;
    }
    JSONObject data = response.getBody().optJSONObject(STATUS_PATH_RESPONSE);
    data = data == null ? null : data.optJSONObject(STATUS_PATH_DATA);
    return data == null ? null : data.optString(STATUS_FIELD, null);
  }
}
