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

package com.etendoerp.go.signup;

import java.util.HashSet;
import java.util.Set;

import javax.servlet.http.HttpServletResponse;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.common.GoRuntimeProperties;
import com.etendoerp.go.rest.AccountRegistrationService;
import com.etendoerp.go.rest.OnboardingFieldLimits;
import com.etendoerp.go.rest.SignupAccountService;

/**
 * ETP-6861 — {@code POST /accounts/{id}/demo/replace} of the signup API: the account's demo is
 * replaced by a new one created in the background, as {@code POST /accounts} creates the first.
 * Answers {@code 202 provisioning} at once; {@code GET /accounts/{id}} reports {@code ready} when the
 * new demo is the account's environment, and the old one has then been retired.
 *
 * <p>Body, optional: {@code companyName} and {@code includeSampleData}; every other company value is
 * the account's current one. Kept out of {@link SignupApiServlet}, which routes to it, so the
 * servlet stays within its method budget.
 */
final class SignupDemoReplacement {

  /**
   * The channels whose key may replace a demo, comma-separated. Replacing discards an environment,
   * so only the channels named here may do it; when unset, {@link #DEFAULT_CHANNELS} applies.
   */
  static final String CHANNELS_PROPERTY = "etendo.go.signup.replaceDemo.channels";
  static final String CHANNELS_ENV = "ETGO_SIGNUP_REPLACE_DEMO_CHANNELS";

  /**
   * TEMPORARY (ETP-6861): the KPI CI uses the {@code agent} channel's key until production has a
   * {@code ci} key and sets {@link #CHANNELS_PROPERTY}; then this goes back to empty (no channel).
   */
  static final String DEFAULT_CHANNELS = "agent";

  static final String CODE_CHANNEL_NOT_ALLOWED = "CHANNEL_NOT_ALLOWED";
  static final String CODE_PROVISIONING_IN_PROGRESS = "PROVISIONING_IN_PROGRESS";
  static final String CODE_OTHER_ENVIRONMENTS = "ACCOUNT_HAS_OTHER_ENVIRONMENTS";

  private static final String FIELD_INCLUDE_SAMPLE_DATA = "includeSampleData";

  /** Runs account work in the context account reads need ({@link SignupApiServlet#runAsSystem}). */
  @FunctionalInterface
  interface SystemRunner {
    /**
     * Runs the given account work.
     *
     * @param work the work to run
     * @throws SignupException when the work refuses the request
     */
    void run(SignupApiServlet.AccountWork work) throws SignupException;
  }

  private SignupDemoReplacement() {
  }

  /**
   * Replaces the account's demo, or refuses.
   *
   * @param runAsSystem runs the reserved-name check in the context account reads need
   * @return the {@code 202} body
   * @throws SignupException the refusal, with its status and code
   */
  static JSONObject replace(String channel, String accountId, JSONObject body,
      SignupAccountService signups, AccountRegistrationService registration,
      SystemRunner runAsSystem) throws SignupException, JSONException {
    if (!channels().contains(channel)) {
      throw new SignupException(HttpServletResponse.SC_FORBIDDEN, CODE_CHANNEL_NOT_ALLOWED, null,
          "This key may not replace demos");
    }
    SignupAccountService.DemoReplacement replacement = parse(body);
    if (replacement.companyName() != null) {
      runAsSystem.run(() -> {
        if (registration.isReservedCompanyName(replacement.companyName())) {
          throw SignupRequest.badRequest(SignupApiServlet.CODE_RESERVED_COMPANY_NAME,
              SignupRequest.FIELD_COMPANY_NAME,
              "This company name is reserved. Choose a different name.");
        }
      });
    }
    SignupException refusal = refusal(signups.replaceDemo(accountId, replacement));
    if (refusal != null) {
      throw refusal;
    }
    return new JSONObject().put("accountId", accountId).put("status", "provisioning");
  }

  /** The channels {@value #CHANNELS_PROPERTY} names, or {@link #DEFAULT_CHANNELS} when unset. */
  static Set<String> channels() {
    String configured = GoRuntimeProperties.readValue(CHANNELS_PROPERTY, CHANNELS_ENV,
        DEFAULT_CHANNELS);
    Set<String> channels = new HashSet<>();
    for (String channel : StringUtils.split(StringUtils.defaultString(configured), ',')) {
      if (StringUtils.isNotBlank(channel)) {
        channels.add(channel.trim());
      }
    }
    return channels;
  }

  /** The optional body; a field left out keeps the account's current value. */
  static SignupAccountService.DemoReplacement parse(JSONObject body) throws SignupException {
    String companyName = null;
    if (body.has(SignupRequest.FIELD_COMPANY_NAME)) {
      companyName = SignupRequest.optionalText(body, SignupRequest.FIELD_COMPANY_NAME);
      if (companyName.isEmpty()) {
        throw SignupRequest.badRequest(SignupRequest.CODE_REQUIRED_FIELD,
            SignupRequest.FIELD_COMPANY_NAME, "companyName cannot be blank");
      }
      if (companyName.length() > OnboardingFieldLimits.CLIENT_NAME) {
        throw new SignupException(HttpServletResponse.SC_BAD_REQUEST,
            OnboardingFieldLimits.ERROR_CODE, SignupRequest.FIELD_COMPANY_NAME,
            OnboardingFieldLimits.CLIENT_NAME, String.format(
                "Field %s must not exceed %d characters", SignupRequest.FIELD_COMPANY_NAME,
                OnboardingFieldLimits.CLIENT_NAME));
      }
    }
    Boolean sampleData = null;
    Object sample = body.opt(FIELD_INCLUDE_SAMPLE_DATA);
    if (sample != null && !JSONObject.NULL.equals(sample)) {
      if (!(sample instanceof Boolean)) {
        throw SignupRequest.badRequest(SignupRequest.CODE_INVALID_REQUEST,
            FIELD_INCLUDE_SAMPLE_DATA, "includeSampleData must be true or false");
      }
      sampleData = (Boolean) sample;
    }
    return new SignupAccountService.DemoReplacement(companyName, sampleData);
  }

  /** The API's answer to a replacement that did not start; {@code null} when it started. */
  static SignupException refusal(SignupAccountService.ReplaceOutcome outcome) {
    switch (outcome) {
      case NOT_FOUND:
        return new SignupException(HttpServletResponse.SC_NOT_FOUND,
            SignupApiServlet.CODE_ACCOUNT_NOT_FOUND, null,
            "No account created through the signup API has this id");
      case NOT_INTERNAL:
        return new SignupException(HttpServletResponse.SC_FORBIDDEN,
            SignupApiServlet.CODE_DOMAIN_NOT_ALLOWED, null,
            "Only accounts of the internal email domains may have their demo replaced");
      case NOT_VERIFIED:
        return conflict(SignupApiServlet.CODE_EMAIL_NOT_VERIFIED,
            "The account has not verified its email");
      case IN_PROGRESS:
        return conflict(CODE_PROVISIONING_IN_PROGRESS,
            "An environment is being created for the account");
      case FAILED:
        return conflict(SignupApiServlet.CODE_ENVIRONMENT_NOT_READY,
            "The account's environment creation failed; retry it instead");
      case OTHER_ENVIRONMENTS:
        return conflict(CODE_OTHER_ENVIRONMENTS, "The account has environments other than its demo");
      default:
        return null;
    }
  }

  private static SignupException conflict(String code, String message) {
    return new SignupException(HttpServletResponse.SC_CONFLICT, code, null, message);
  }
}
