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
package com.etendoerp.go.support;

import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.featureflags.FeatureFlagContext;
import com.etendoerp.go.featureflags.GoFeatureFlags;

/**
 * The per-account flags of the unified help and support (Epic ETP-3504, 11-26), evaluated in one
 * place: here. The browser reads {@code capabilities.unifiedSupportCopilot}; the AI BFF reads
 * {@code GET /sws/support/capabilities}; ValerIA receives her flags in the ADK session state.
 * None of them evaluates a flag itself. Never throws: any failure reads {@code false} (old behaviour).
 */
public final class SupportFeatureFlags {

  /** JSON key of the capability, in {@code SFWindowAccessMap} and {@code /sws/support/capabilities}. */
  public static final String CAPABILITY_UNIFIED_SUPPORT_COPILOT = "unifiedSupportCopilot";

  /** JSON key of the native-support capability in {@code /sws/support/capabilities} (Epic ETP-3504, 11-30). */
  public static final String CAPABILITY_COPILOT_NATIVE_SUPPORT = "copilotNativeSupport";

  /** JSON key of the roadmap-tool capability in {@code /sws/support/capabilities} (Epic ETP-3504, 12-14). */
  public static final String CAPABILITY_SUPPORT_ROADMAP_TOOL = "supportRoadmapTool";

  /** JSON keys of the answer-quality, turn-logging, strong-model and code-search capabilities (Epic ETP-3504, 12-14). */
  public static final String CAPABILITY_SUPPORT_ANSWER_QUALITY = "supportAnswerQuality";
  public static final String CAPABILITY_SUPPORT_TURN_LOGGING = "supportTurnLogging";
  public static final String CAPABILITY_SUPPORT_STRONG_MODEL = "supportStrongModel";
  public static final String CAPABILITY_SUPPORT_CODE_SEARCH = "supportCodeSearch";

  /** JSON key of the user-features capability (Epic ETP-3504, 12-15). */
  public static final String CAPABILITY_SUPPORT_USER_FEATURES = "supportUserFeatures";

  /** JSON key: the tenant runs in a trial (demo) environment. The AI BFF applies stricter usage limits (ETP-6785). */
  public static final String CAPABILITY_TRIAL = "trial";

  /** JSON key: the AD user id of the caller, the key of the AI BFF's per-account usage limits. */
  public static final String CAPABILITY_ACCOUNT = "account";

  /** JSON key: the client id of the caller, the key of the AI BFF's per-tenant usage limits. */
  public static final String CAPABILITY_TENANT = "tenant";
  /** JSON key of the ticket follow-up capability (Epic ETP-3504). */
  public static final String CAPABILITY_SUPPORT_TICKET_FOLLOWUP = "supportTicketFollowup";
  /** JSON key of the human-turns capability (Epic ETP-3504). */
  public static final String CAPABILITY_SUPPORT_HUMAN_TURNS = "supportHumanTurns";

  private SupportFeatureFlags() {
  }

  static boolean isEnabled(String flagKey, String accountEmail, String clientId) {
    return GoFeatureFlags.isEnabled(flagKey, FeatureFlagContext.forAccount(accountEmail)
        .with(FeatureFlagContext.ATTRIBUTE_CLIENT_ID, clientId));
  }

  /**
   * Whether the Copilot is the unified help and support window for this account.
   *
   * @param accountEmail the {@code ETGO_ACCOUNT} email; blank matches no per-account rule
   * @param clientId the tenant; blank is omitted
   * @return {@code true} only when the flag resolves to on
   */
  public static boolean unifiedSupportCopilot(String accountEmail, String clientId) {
    return isEnabled(GoFeatureFlags.FLAG_UNIFIED_SUPPORT_COPILOT, accountEmail, clientId);
  }

  /**
   * Whether the Copilot answers support itself (without ValerIA) for this account. It only counts
   * on top of the unified help and support: both flags must resolve to on.
   *
   * @param accountEmail the {@code ETGO_ACCOUNT} email; blank matches no per-account rule
   * @param clientId the tenant; blank is omitted
   * @return {@code true} only when the unified flag and the native flag are both on
   */
  public static boolean copilotNativeSupport(String accountEmail, String clientId) {
    return unifiedSupportCopilot(accountEmail, clientId)
        && isEnabled(GoFeatureFlags.FLAG_COPILOT_NATIVE_SUPPORT, accountEmail, clientId);
  }

  /**
   * Whether the Copilot has the roadmap tool and opens support tickets for ideas and reports. It only
   * counts on top of the native support: the unified, the native and this flag must all resolve to on.
   *
   * @param accountEmail the {@code ETGO_ACCOUNT} email; blank matches no per-account rule
   * @param clientId the tenant; blank is omitted
   * @return {@code true} only when native support and the roadmap-tool flag are both on
   */
  public static boolean supportRoadmapTool(String accountEmail, String clientId) {
    return copilotNativeSupport(accountEmail, clientId)
        && isEnabled(GoFeatureFlags.FLAG_SUPPORT_ROADMAP_TOOL, accountEmail, clientId);
  }

  /**
   * The answer-quality prompt rules of the native support; needs native support on as well.
   *
   * @param accountEmail the {@code ETGO_ACCOUNT} email; blank matches no per-account rule
   * @param clientId the tenant; blank is omitted
   * @return {@code true} only when native support and this flag are both on
   */
  public static boolean supportAnswerQuality(String accountEmail, String clientId) {
    return copilotNativeSupport(accountEmail, clientId)
        && isEnabled(GoFeatureFlags.FLAG_SUPPORT_ANSWER_QUALITY, accountEmail, clientId);
  }

  /**
   * The per-turn diagnostics log line of the AI BFF; needs native support on as well.
   *
   * @param accountEmail the {@code ETGO_ACCOUNT} email; blank matches no per-account rule
   * @param clientId the tenant; blank is omitted
   * @return {@code true} only when native support and this flag are both on
   */
  public static boolean supportTurnLogging(String accountEmail, String clientId) {
    return copilotNativeSupport(accountEmail, clientId)
        && isEnabled(GoFeatureFlags.FLAG_SUPPORT_TURN_LOGGING, accountEmail, clientId);
  }

  /**
   * The stronger model of the native support (the AI BFF reads its id from the environment); needs native
   * support on as well.
   *
   * @param accountEmail the {@code ETGO_ACCOUNT} email; blank matches no per-account rule
   * @param clientId the tenant; blank is omitted
   * @return {@code true} only when native support and this flag are both on
   */
  public static boolean supportStrongModel(String accountEmail, String clientId) {
    return copilotNativeSupport(accountEmail, clientId)
        && isEnabled(GoFeatureFlags.FLAG_SUPPORT_STRONG_MODEL, accountEmail, clientId);
  }

  /**
   * The verified Jira ticket creation of the support escalation (recover after a timeout, no duplicates); needs
   * native support on as well.
   *
   * @param accountEmail the {@code ETGO_ACCOUNT} email; blank matches no per-account rule
   * @param clientId the tenant; blank is omitted
   * @return {@code true} only when native support and this flag are both on
   */
  public static boolean supportJiraCreateVerify(String accountEmail, String clientId) {
    return copilotNativeSupport(accountEmail, clientId)
        && isEnabled(GoFeatureFlags.FLAG_SUPPORT_JIRA_CREATE_VERIFY, accountEmail, clientId);
  }

  /**
   * The read-only code search of the native support ({@code POST /sws/support/code-search}); needs native
   * support on as well.
   *
   * @param accountEmail the {@code ETGO_ACCOUNT} email; blank matches no per-account rule
   * @param clientId the tenant; blank is omitted
   * @return {@code true} only when native support and this flag are both on
   */
  public static boolean supportCodeSearch(String accountEmail, String clientId) {
    return copilotNativeSupport(accountEmail, clientId)
        && isEnabled(GoFeatureFlags.FLAG_SUPPORT_CODE_SEARCH, accountEmail, clientId);
  }

  /**
   * The user's own product features ({@code POST /sws/support/features}, flag state on the roadmap items); needs
   * native support on as well.
   *
   * @param accountEmail the {@code ETGO_ACCOUNT} email; blank matches no per-account rule
   * @param clientId the tenant; blank is omitted
   * @return {@code true} only when native support and this flag are both on
   */
  public static boolean supportUserFeatures(String accountEmail, String clientId) {
    return copilotNativeSupport(accountEmail, clientId)
        && isEnabled(GoFeatureFlags.FLAG_SUPPORT_USER_FEATURES, accountEmail, clientId);
  }

  /**
   * Following up on the user's own support tickets ({@code /sws/support/tickets}, {@code previousTicket} on the
   * escalation); needs native support and the roadmap tool on as well.
   *
   * @param accountEmail the {@code ETGO_ACCOUNT} email; blank matches no per-account rule
   * @param clientId the tenant; blank is omitted
   * @return {@code true} only when native support, the roadmap tool and this flag are all on
   */
  public static boolean supportTicketFollowup(String accountEmail, String clientId) {
    return supportRoadmapTool(accountEmail, clientId)
        && isEnabled(GoFeatureFlags.FLAG_SUPPORT_TICKET_FOLLOWUP, accountEmail, clientId);
  }

  /**
   * The assistant stays quiet while the user talks to a support person (human takeover on a person's reply); needs
   * native support on as well.
   *
   * @param accountEmail the {@code ETGO_ACCOUNT} email; blank matches no per-account rule
   * @param clientId the tenant; blank is omitted
   * @return {@code true} only when native support and this flag are both on
   */
  public static boolean supportHumanTurns(String accountEmail, String clientId) {
    return copilotNativeSupport(accountEmail, clientId)
        && isEnabled(GoFeatureFlags.FLAG_SUPPORT_HUMAN_TURNS, accountEmail, clientId);
  }

  /**
   * ValerIA's flags for a new conversation, keyed by flag name, as the ADK session state's
   * {@code flags} object.
   *
   * @param accountEmail the {@code ETGO_ACCOUNT} email
   * @param clientId the tenant
   * @return the flags object (every key always present)
   */
  static JSONObject valeriaFlags(String accountEmail, String clientId) {
    JSONObject flags = new JSONObject();
    try {
      // ValerIA's own diagnostics (server log, GitHub, known errors) belong to the unified help.
      flags.put(GoFeatureFlags.FLAG_UNIFIED_SUPPORT_COPILOT,
          isEnabled(GoFeatureFlags.FLAG_UNIFIED_SUPPORT_COPILOT, accountEmail, clientId));
      flags.put(GoFeatureFlags.FLAG_SUPPORT_TICKET_ON_ESCALATION_ONLY,
          isEnabled(GoFeatureFlags.FLAG_SUPPORT_TICKET_ON_ESCALATION_ONLY, accountEmail, clientId));
      flags.put(GoFeatureFlags.FLAG_SUPPORT_DIRECT_ESCALATION,
          isEnabled(GoFeatureFlags.FLAG_SUPPORT_DIRECT_ESCALATION, accountEmail, clientId));
    } catch (JSONException e) {
      // Cannot happen with string keys and boolean values; an empty object means "all off".
    }
    return flags;
  }
}
