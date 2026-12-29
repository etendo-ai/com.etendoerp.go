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

package com.etendoerp.go.hubspot;

import static com.etendoerp.go.hubspot.HubSpotValues.describe;
import static com.etendoerp.go.hubspot.HubSpotValues.payloadOf;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.hubspot.HubSpotClient.HubSpotUnreachableException;
import com.etendoerp.go.hubspot.HubSpotClient.Response;
import com.etendoerp.go.hubspot.HubSpotEventSender.Outcome;
import com.etendoerp.go.hubspot.HubSpotOutboxStore.PendingEvent;

/**
 * ETP-6363 — sends the {@code SIGNUP_FORM} event: the sign-up, submitted to marketing's sign-up
 * form with its lead attribution. HubSpot creates or updates the contact, joins it to the visits of
 * its cookie and records the conversion, so the contact gets its original source (Google,
 * LinkedIn, an ad) instead of "Offline". Only what is known at sign-up: the trial dates and the
 * company come with {@code DEMO_READY}, whose update does not change the source.
 *
 * <p>Submitted once: a refusal is final (a field the form lacks), so the account's event then
 * creates the contact through the CRM API instead of waiting for it.
 */
class HubSpotSignupFormSender {

  private static final Logger log = LogManager.getLogger(HubSpotSignupFormSender.class);
  private static final String LEGAL_CONSENT_OPTIONS = "legalConsentOptions";
  /** HubSpot's error type for a submitted field the form does not have. */
  private static final String FIELD_NOT_IN_FORM = "FIELD_NOT_IN_FORM";
  /** The contact property holding the promotional-mail checkbox, created by marketing. */
  static final String MARKETING_CONSENT_FIELD = "etendo_consentimiento_marketing";
  /** Each campaign parameter of the landing page and the contact property it goes to. */
  static final Map<String, String> CAMPAIGN_FIELDS = campaignFields();

  private static Map<String, String> campaignFields() {
    Map<String, String> fields = new LinkedHashMap<>();
    for (String parameter : new String[] { "source", "medium", "campaign", "content" }) {
      fields.put("utm_" + parameter, "utm_" + parameter + "_entrada");
    }
    return Collections.unmodifiableMap(fields);
  }

  private final HubSpotClient client;
  private final HubSpotSignupForm signupForm;

  HubSpotSignupFormSender(HubSpotClient client, HubSpotSignupForm signupForm) {
    this.client = client;
    this.signupForm = signupForm;
  }

  /**
   * Submits the sign-up.
   *
   * @param event   the {@code SIGNUP_FORM} row
   * @param contact the contact's own properties, from which the form fields are taken
   * @return what became of it
   */
  Outcome send(PendingEvent event, JSONObject contact) throws JSONException {
    if (!signupForm.isEnabled()) {
      return Outcome.skipped("No HubSpot sign-up form is configured");
    }
    JSONArray fields = new JSONArray();
    for (String name : HubSpotEventSender.SIGNUP_FORM_FIELDS) {
      putField(fields, name, contact.optString(name, null));
    }
    JSONObject signupContext = payloadOf(event);
    JSONArray marketingFields = marketingFields(event, signupContext);
    JSONArray allFields = new JSONArray();
    for (JSONArray part : new JSONArray[] { fields, marketingFields }) {
      for (int i = 0; i < part.length(); i++) {
        allFields.put(part.get(i));
      }
    }
    JSONObject body = new JSONObject().put("fields", allFields);
    JSONObject context = formContext(signupContext);
    if (context.length() > 0) {
      body.put("context", context);
    }
    JSONObject consent = legalConsentOptions(signupContext);
    if (consent != null) {
      body.put(LEGAL_CONSENT_OPTIONS, consent);
    }
    Response response;
    try {
      response = submit(body);
      if (marketingFields.length() > 0 && isMissingField(response)) {
        // The campaign and consent fields only exist once marketing adds them to the form, and
        // HubSpot refuses a submission with a field its form lacks: without them the contact
        // still gets its source. Logged, so the missing fields show.
        log.warn("HubSpot refused the marketing fields of account {}; sending the sign-up without"
            + " them: {}", event.accountId(), describe("POST", signupForm.submitPath(), response));
        body.put("fields", fields);
        response = submit(body);
      }
      if (consent != null && isRefused(response)) {
        // A consent HubSpot does not take (an unknown subscription type, say) must not cost the
        // contact its source: the sign-up goes again without it, and the refusal is logged.
        log.warn("HubSpot refused the consent of account {}; sending the sign-up without it: {}",
            event.accountId(), describe("POST", signupForm.submitPath(), response));
        body.remove(LEGAL_CONSENT_OPTIONS);
        response = submit(body);
      }
    } catch (HubSpotUnreachableException e) {
      return Outcome.retry(e.getMessage());
    }
    if (response.isSuccess()) {
      return Outcome.sent(null);
    }
    String reason = describe("POST", signupForm.submitPath(), response);
    if (response.isRetryable()) {
      return Outcome.retry(reason);
    }
    // Usually a field the form does not have: worth the response in the log (marketing's spec).
    log.warn("HubSpot refused the sign-up form of account {}: {}", event.accountId(), reason);
    return Outcome.failed(reason);
  }

  private static boolean isRefused(Response response) {
    return !response.isSuccess() && !response.isRetryable();
  }

  /** HubSpot's refusal of a field its form does not have. */
  private static boolean isMissingField(Response response) {
    return isRefused(response) && StringUtils.contains(response.body(), FIELD_NOT_IN_FORM);
  }

  private static void putField(JSONArray fields, String name, String value) throws JSONException {
    if (StringUtils.isNotBlank(value)) {
      fields.put(new JSONObject().put("objectTypeId", HubSpotEventSender.CONTACT_OBJECT_TYPE)
          .put("name", name)
          .put("value", value));
    }
  }

  /**
   * Marketing's request (Dec 2026): the campaign the visitor landed with, as the contact's
   * {@code utm_*_entrada} properties, and the promotional-mail checkbox as an explicit
   * {@code si}/{@code no} any workflow can read without deducing it from the legal basis.
   *
   * <p>The campaign comes from the landing page the sign-up kept ({@code pageUri}), only the four
   * parameters marketing names, as they came and only those present. A sign-up that recorded no
   * checkbox state counts as {@code no}, never as consent.
   */
  JSONArray marketingFields(PendingEvent event, JSONObject signupContext) throws JSONException {
    JSONArray fields = new JSONArray();
    Map<String, String> campaign = campaignParameters(
        signupContext.optString(HubSpotOutbox.FIELD_PAGE_URI, null));
    for (Map.Entry<String, String> parameter : CAMPAIGN_FIELDS.entrySet()) {
      putField(fields, parameter.getValue(), campaign.get(parameter.getKey()));
    }
    if (!signupContext.has(HubSpotOutbox.FIELD_MARKETING_CONSENT)) {
      log.info("The sign-up of account {} carries no marketing consent; HubSpot gets 'no'",
          event.accountId());
    }
    putField(fields, MARKETING_CONSENT_FIELD,
        signupContext.optBoolean(HubSpotOutbox.FIELD_MARKETING_CONSENT, false) ? "si" : "no");
    return fields;
  }

  /**
   * The first value of each query parameter of a web address, decoded; empty values are left out.
   *
   * @param pageUri the address, possibly {@code null} or malformed
   * @return the parameters, empty when there are none
   */
  static Map<String, String> campaignParameters(String pageUri) {
    Map<String, String> parameters = new LinkedHashMap<>();
    String query = StringUtils.substringAfter(StringUtils.trimToEmpty(pageUri), "?");
    for (String pair : StringUtils.split(StringUtils.substringBefore(query, "#"), '&')) {
      String name = decode(StringUtils.substringBefore(pair, "="));
      String value = StringUtils.trimToNull(decode(StringUtils.substringAfter(pair, "=")));
      if (name != null && value != null) {
        parameters.putIfAbsent(name, value);
      }
    }
    return parameters;
  }

  private static String decode(String value) {
    try {
      return URLDecoder.decode(value, StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private Response submit(JSONObject body) throws HubSpotUnreachableException {
    return client.send(signupForm.baseUrl(), "POST", signupForm.submitPath(), body);
  }

  /**
   * ETP-6363 — the consent the visitor gave by signing up, with the texts they were shown, which
   * HubSpot keeps as its proof: the notice (consent to process) and, when the marketing
   * subscription is configured, the promotional-mail checkbox with its state, sent also when it
   * was unticked.
   *
   * @return the {@code legalConsentOptions}, or {@code null} when the sign-up kept no notice
   */
  JSONObject legalConsentOptions(JSONObject signupContext) throws JSONException {
    String notice = StringUtils.trimToNull(
        signupContext.optString(HubSpotOutbox.FIELD_CONSENT_TEXT, null));
    if (notice == null) {
      return null;
    }
    JSONObject consent = new JSONObject().put("consentToProcess", true).put("text", notice);
    String label = StringUtils.trimToNull(
        signupContext.optString(HubSpotOutbox.FIELD_COMMUNICATIONS_TEXT, null));
    if (label != null && signupForm.subscriptionTypeId() != null) {
      consent.put("communications", new JSONArray().put(new JSONObject()
          .put("value", signupContext.optBoolean(HubSpotOutbox.FIELD_MARKETING_CONSENT, false))
          .put("subscriptionTypeId", signupForm.subscriptionTypeId().longValue())
          .put("text", label)));
    }
    return new JSONObject().put("consent", consent);
  }

  /** The visitor cookie (only when there is one), the page and its title. */
  private static JSONObject formContext(JSONObject signupContext) throws JSONException {
    JSONObject context = new JSONObject();
    for (String field : new String[] { HubSpotOutbox.FIELD_HUTK, HubSpotOutbox.FIELD_PAGE_URI,
        HubSpotOutbox.FIELD_PAGE_NAME }) {
      String value = StringUtils.trimToNull(signupContext.optString(field, null));
      if (value != null) {
        context.put(field, value);
      }
    }
    return context;
  }
}
