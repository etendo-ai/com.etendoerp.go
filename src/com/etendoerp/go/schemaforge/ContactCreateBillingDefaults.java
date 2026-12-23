/*
 *************************************************************************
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
 *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.handlers.ContactSepaMandateDefaults;

/**
 * The billing preferences a new contact is saved without, for {@link BusinessPartnerHandler}
 * (contacts / businessPartner). Not a framework util: only that customization calls it.
 *
 * <p>The app fills them in after the contact exists, so a create clears the ones a defaults pass
 * put in. A value the caller itself sent is kept on every channel — ETP-5852 (M-106) for MCP,
 * ETP-6822 for REST single, REST batch and the public API, where it was dropped without a word.
 * Two halves: {@link #strip} in the pre-hook, which records what the caller sent on the context
 * ({@link #ATTR_CALLER_BILLING_FIELDS}), and {@link #clearDefaulted} in
 * {@code completeFilteredWrite}, which runs after the REST defaults pass and the callouts, when the
 * body can no longer say what the caller sent.
 */
final class ContactCreateBillingDefaults {

  /** The billing preferences of {@code C_BPartner}, as DAL property names. */
  static final Set<String> BILLING_FIELDS = Set.of("priceList", "paymentMethod", "paymentTerms",
      "account", "customerBlocking", "purchasePricelist", "pOPaymentMethod", "pOPaymentTerms",
      "pOFinancialAccount", "vendorBlocking");

  /**
   * ETP-6822: the {@code Set<String>} of billing preferences the caller sent on a create, recorded
   * by {@link #strip} for {@link #clearDefaulted} on the same request context.
   */
  static final String ATTR_CALLER_BILLING_FIELDS = "BusinessPartnerHandler.callerBillingFields";

  private static final String METHOD_POST = "POST";
  private static final String IDENTIFIER_SUFFIX = "$_identifier";

  private ContactCreateBillingDefaults() {
  }

  /**
   * Clears from a create body every billing preference the caller did not send, in every write
   * section, and records the ones it sent ({@link #ATTR_CALLER_BILLING_FIELDS}).
   */
  static void strip(NeoContext ctx, JSONObject body) {
    Set<String> callerSent = callerSentBillingFields(ctx, body);
    ctx.setAttribute(ATTR_CALLER_BILLING_FIELDS, callerSent);
    for (JSONObject section : ContactSepaMandateDefaults.writeSections(body)) {
      removeBillingKeys(section, callerSent);
    }
  }

  /**
   * The billing preferences the caller itself chose on this create. When the channel ran a defaults
   * pass before the pre-hook it hands over the keys the caller sent
   * ({@link NeoContext#ATTR_CLIENT_PROVIDED_FIELDS}: MCP {@code etendo_create}, {@code etendo_batch})
   * and that set decides; MCP without it keeps none, as before ETP-6822. Otherwise (REST single,
   * REST batch, public API) the body is what the caller sent, so key presence decides. Either way an
   * explicit {@code null} is not a choice: it is stripped like an absent key, so the column default
   * applies ({@code customerBlocking} and {@code vendorBlocking} are NOT NULL, default 'N').
   */
  static Set<String> callerSentBillingFields(NeoContext ctx, JSONObject body) {
    Object provided = ctx.getAttribute(NeoContext.ATTR_CLIENT_PROVIDED_FIELDS);
    if (provided == null && ctx.isMcpOrigin()) {
      return Collections.emptySet();
    }
    JSONObject section = ContactIdentityRules.persistedSection(body);
    Set<String> sent = new HashSet<>();
    for (String key : BILLING_FIELDS) {
      boolean named = provided instanceof Collection<?> sentKeys
          ? sentKeys.contains(key)
          : section.has(key);
      if (named && !section.isNull(key)) {
        sent.add(key);
      }
    }
    return sent;
  }

  /**
   * Second half of {@link #strip}, on the REST create path (single and batch), which fills
   * mandatory defaults and runs the callouts after the pre-hook — they may put a billing preference
   * back. Clears every one the caller did not send; without {@link #strip}'s record, all of them.
   * Until ETP-6822 this ran in {@code NeoCrudHandler} under a spec-name check and cleared the
   * caller's values too. Only a POST is touched; MCP {@code etendo_create} does not reach it (its
   * pre-hook already runs after its defaults pass).
   */
  static void clearDefaulted(NeoContext context, JSONObject body) {
    if (context == null || body == null || !METHOD_POST.equals(context.getHttpMethod())) {
      return;
    }
    Object recorded = context.getAttribute(ATTR_CALLER_BILLING_FIELDS);
    Collection<?> callerSent = recorded instanceof Collection<?> recordedKeys
        ? recordedKeys : Collections.emptySet();
    removeBillingKeys(body, callerSent);
  }

  private static void removeBillingKeys(JSONObject section, Collection<?> keep) {
    for (String key : BILLING_FIELDS) {
      if (!keep.contains(key)) {
        section.remove(key);
        section.remove(key + IDENTIFIER_SUFFIX);
      }
    }
  }
}
