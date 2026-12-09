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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;

import com.etendoerp.go.schemaforge.email.EmailContractCommandSupport;

/**
 * Who a renewal of an expired portal link may go to (ETP-6209, QA/PO rule of 2026-11-27).
 *
 * <p><b>A link renews only to the customer's own addresses.</b> Of the expired link's To and CC,
 * only the addresses that are, <i>at renewal time</i>, the customer's email
 * ({@code C_BPartner.EM_ETGO_EMAIL}) or the email of one of its active contact persons
 * ({@code AD_User} of that Business Partner, same tenant) qualify. The comparison is trimmed and
 * case-insensitive. A stored customer email field may hold several addresses
 * ({@code "a@x.com; b@x.com"}, or separated by commas or blanks): each one counts on its own. A link
 * sent to anyone else keeps its normal lifetime but is never renewed: the
 * portal tells whoever opens it to ask the issuing company to send the document again.
 *
 * <ul>
 *   <li><b>Every address keeps its original role</b>: a qualifying To stays in To, a qualifying CC
 *       stays in CC.</li>
 *   <li><b>An email needs a To</b>: when no To address qualifies but some CC address does, those
 *       CC addresses become the To of the renewal (and the CC is left empty).</li>
 *   <li><b>Only valid addresses qualify</b>, by the same syntax check the renewal email applies
 *       ({@link EmailContractCommandSupport#isValidEmail}), before emptiness and the CC promotion
 *       are decided — so a malformed stored address never makes a link look renewable when the
 *       email would then have nobody to go to.</li>
 *   <li><b>Each address once</b>: compared case-insensitively, the first spelling is kept and To
 *       wins over CC, so the email never lists an address twice.</li>
 *   <li><b>None qualifies</b>: {@link #isEmpty()} — the link is not renewable.</li>
 *   <li><b>Some but not all qualify</b>: {@link #isPartial()} — the renewal goes to the qualifying
 *       subset only, and the portal says so. Counted on distinct addresses, so an address repeated
 *       in the link (twice, or in both To and CC) never makes a renewal partial.</li>
 * </ul>
 *
 * <p>Pure: built from the link and the customer's current addresses, so it reads no data itself.
 * The addresses are looked up by {@link PortalLinkService#renewalRecipients}.
 */
public final class PortalRenewalRecipients {

  /** What may separate several addresses stored in one email field: commas, semicolons, blanks. */
  private static final Pattern STORED_SEPARATORS = Pattern.compile("[,;\\s]+");

  private final List<String> to;
  private final List<String> cc;
  private final boolean partial;

  private PortalRenewalRecipients(List<String> to, List<String> cc, boolean partial) {
    this.to = Collections.unmodifiableList(to);
    this.cc = Collections.unmodifiableList(cc);
    this.partial = partial;
  }

  /**
   * Filters a link's recipients down to the customer's own addresses.
   *
   * @param link the expired link, whose To and CC are filtered
   * @param customerEmails the customer's email and its active contact persons' emails, as stored
   *     (split on commas, semicolons and blanks, and normalized here)
   * @return the recipients a renewal may go to
   */
  public static PortalRenewalRecipients of(PortalLink link, Collection<String> customerEmails) {
    Set<String> allowed = customerEmails == null ? Collections.emptySet()
        : customerEmails.stream().filter(Objects::nonNull)
            .flatMap(STORED_SEPARATORS::splitAsStream)
            .map(PortalRenewalRecipients::normalize)
            .filter(StringUtils::isNotEmpty).collect(Collectors.toSet());
    List<String> originalTo = link == null ? Collections.emptyList() : link.getRecipientsTo();
    List<String> originalCc = link == null ? Collections.emptyList() : link.getRecipientsCc();
    // One set across To then CC: an address is kept once, To wins over CC.
    Set<String> kept = new HashSet<>();
    List<String> to = qualifying(originalTo, allowed, kept);
    List<String> cc = qualifying(originalCc, allowed, kept);
    // On distinct addresses: the same address twice (or in To and CC) never makes it partial.
    boolean partial = distinctKeys(originalTo, originalCc).size() > distinctKeys(to, cc).size();
    if (to.isEmpty() && !cc.isEmpty()) {
      return new PortalRenewalRecipients(cc, new ArrayList<>(), partial);
    }
    return new PortalRenewalRecipients(to, cc, partial);
  }

  /**
   * The key two addresses are compared by: trimmed and lower-cased.
   *
   * @param email an address, may be {@code null}
   * @return the key, {@code ""} for a blank address
   */
  static String normalize(String email) {
    return StringUtils.trimToEmpty(email).toLowerCase(Locale.ROOT);
  }

  private static Set<String> distinctKeys(List<String> first, List<String> second) {
    Set<String> keys = new HashSet<>();
    for (List<String> addresses : Arrays.asList(first, second)) {
      if (addresses != null) {
        addresses.stream().map(PortalRenewalRecipients::normalize)
            .filter(StringUtils::isNotEmpty).forEach(keys::add);
      }
    }
    return keys;
  }

  /**
   * The addresses that are the customer's, syntactically valid by the same check every email
   * contract applies ({@link EmailContractCommandSupport#isValidEmail}) and not already kept.
   */
  private static List<String> qualifying(List<String> addresses, Set<String> allowed,
      Set<String> alreadyKept) {
    List<String> kept = new ArrayList<>();
    if (addresses == null) {
      return kept;
    }
    for (String address : addresses) {
      String key = normalize(address);
      if (allowed.contains(key) && EmailContractCommandSupport.isValidEmail(address)
          && alreadyKept.add(key)) {
        kept.add(address.trim());
      }
    }
    return kept;
  }

  /** @return the To of the renewal; never empty unless {@link #isEmpty()} */
  public List<String> getTo() {
    return to;
  }

  /** @return the CC of the renewal */
  public List<String> getCc() {
    return cc;
  }

  /** @return {@code true} when no recipient of the link qualifies: the link is not renewable */
  public boolean isEmpty() {
    return to.isEmpty();
  }

  /** @return {@code true} when some, but not all, of the link's recipients were left out */
  public boolean isPartial() {
    return partial && !isEmpty();
  }
}
