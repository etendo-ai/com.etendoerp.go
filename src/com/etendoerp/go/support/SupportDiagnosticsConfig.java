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

import com.etendoerp.go.common.ConfigPropertyReader;

/**
 * Settings of the Copilot's support diagnostics ({@code POST /sws/support/diagnostics}, plan 11-30
 * F3): where the roadmap and the open issues come from (GitHub) and where the server log of the
 * failed requests comes from (Datadog). Port of the {@code GITHUB_*} and {@code DATADOG_*} settings
 * of ValerIA (support-agent-go-adk, config.py).
 *
 * Resolution order per value, as {@link JiraConfig}: JVM system property &gt; {@code Openbravo.properties}
 * &gt; environment variable &gt; default. No credential has a default: without a GitHub token the
 * GitHub part is off, without both Datadog keys the server log is off.
 */
final class SupportDiagnosticsConfig {

  static final String PROP_GITHUB_TOKEN = "support.github.token";
  static final String PROP_GITHUB_REPO = "support.github.repo";
  static final String PROP_ROADMAP_OWNER = "support.github.roadmap.owner";
  static final String PROP_ROADMAP_NUMBER = "support.github.roadmap.number";
  static final String PROP_BFF_SECRET = "support.bff.secret";
  static final String PROP_DATADOG_API_KEY = "support.datadog.api.key";
  static final String PROP_DATADOG_APP_KEY = "support.datadog.app.key";
  static final String PROP_DATADOG_API_URL = "support.datadog.api.url";
  static final String PROP_DATADOG_LOGS_QUERY = "support.datadog.logs.query";
  static final String PROP_DATADOG_LOGS_ENVIRONMENTS = "support.datadog.logs.environments";

  static final String ENV_GITHUB_TOKEN = "ETGO_SUPPORT_GITHUB_TOKEN";
  static final String ENV_GITHUB_REPO = "ETGO_SUPPORT_GITHUB_REPO";
  static final String ENV_ROADMAP_OWNER = "ETGO_SUPPORT_GITHUB_ROADMAP_OWNER";
  static final String ENV_ROADMAP_NUMBER = "ETGO_SUPPORT_GITHUB_ROADMAP_NUMBER";
  static final String ENV_BFF_SECRET = "ETGO_SUPPORT_BFF_SECRET";
  static final String ENV_DATADOG_API_KEY = "ETGO_SUPPORT_DATADOG_API_KEY";
  static final String ENV_DATADOG_APP_KEY = "ETGO_SUPPORT_DATADOG_APP_KEY";
  static final String ENV_DATADOG_API_URL = "ETGO_SUPPORT_DATADOG_API_URL";
  static final String ENV_DATADOG_LOGS_QUERY = "ETGO_SUPPORT_DATADOG_LOGS_QUERY";
  static final String ENV_DATADOG_LOGS_ENVIRONMENTS = "ETGO_SUPPORT_DATADOG_LOGS_ENVIRONMENTS";

  static final String DEFAULT_GITHUB_REPO = "etendo-ai/etendo-ai";
  static final String DEFAULT_ROADMAP_OWNER = "etendo-ai";
  static final int DEFAULT_ROADMAP_NUMBER = 1; // "Etendo AI Roadmap"
  static final String DEFAULT_DATADOG_API_URL = "https://api.datadoghq.eu";
  /** The log group pins the query to the core of production (Datadog has no other environment's core logs). */
  static final String DEFAULT_DATADOG_LOGS_QUERY = "@aws.awslogs.logGroup:\"/ecs/etendo-production\"";
  static final String DEFAULT_DATADOG_LOGS_ENVIRONMENTS = "app.etendo.ai,app.etendo.software";

  final String githubToken;
  final String githubRepo;
  final String roadmapOwner;
  final int roadmapNumber;
  final String bffSecret;
  final String datadogApiKey;
  final String datadogAppKey;
  final String datadogApiUrl;
  final String datadogLogsQuery;
  final String datadogLogsEnvironments;

  private SupportDiagnosticsConfig(Builder b) {
    this.githubToken = b.githubToken;
    this.githubRepo = b.githubRepo;
    this.roadmapOwner = b.roadmapOwner;
    this.roadmapNumber = b.roadmapNumber;
    this.bffSecret = b.bffSecret;
    this.datadogApiKey = b.datadogApiKey;
    this.datadogAppKey = b.datadogAppKey;
    this.datadogApiUrl = b.datadogApiUrl;
    this.datadogLogsQuery = b.datadogLogsQuery;
    this.datadogLogsEnvironments = b.datadogLogsEnvironments;
  }

  static Builder builder() {
    return new Builder();
  }

  /** Step by step construction of a {@link SupportDiagnosticsConfig}; every value starts null (0 for the number). */
  static final class Builder {
    private String githubToken;
    private String githubRepo;
    private String roadmapOwner;
    private int roadmapNumber;
    private String bffSecret;
    private String datadogApiKey;
    private String datadogAppKey;
    private String datadogApiUrl;
    private String datadogLogsQuery;
    private String datadogLogsEnvironments;

    Builder githubToken(String value) {
      this.githubToken = value;
      return this;
    }

    Builder githubRepo(String value) {
      this.githubRepo = value;
      return this;
    }

    Builder roadmapOwner(String value) {
      this.roadmapOwner = value;
      return this;
    }

    Builder roadmapNumber(int value) {
      this.roadmapNumber = value;
      return this;
    }

    Builder bffSecret(String value) {
      this.bffSecret = value;
      return this;
    }

    Builder datadogApiKey(String value) {
      this.datadogApiKey = value;
      return this;
    }

    Builder datadogAppKey(String value) {
      this.datadogAppKey = value;
      return this;
    }

    Builder datadogApiUrl(String value) {
      this.datadogApiUrl = value;
      return this;
    }

    Builder datadogLogsQuery(String value) {
      this.datadogLogsQuery = value;
      return this;
    }

    Builder datadogLogsEnvironments(String value) {
      this.datadogLogsEnvironments = value;
      return this;
    }

    SupportDiagnosticsConfig build() {
      return new SupportDiagnosticsConfig(this);
    }
  }

  /** Re-reads every value on each call, so a config change needs no restart (and tests see their own values). */
  static SupportDiagnosticsConfig fromRuntime() {
    return builder()
        .githubToken(ConfigPropertyReader.readConfigValue(PROP_GITHUB_TOKEN, ENV_GITHUB_TOKEN, null))
        .githubRepo(ConfigPropertyReader.readConfigValue(PROP_GITHUB_REPO, ENV_GITHUB_REPO, DEFAULT_GITHUB_REPO))
        .roadmapOwner(ConfigPropertyReader.readConfigValue(PROP_ROADMAP_OWNER, ENV_ROADMAP_OWNER,
            DEFAULT_ROADMAP_OWNER))
        .roadmapNumber(parseNumber(ConfigPropertyReader.readConfigValue(PROP_ROADMAP_NUMBER, ENV_ROADMAP_NUMBER,
            null)))
        .bffSecret(ConfigPropertyReader.readConfigValue(PROP_BFF_SECRET, ENV_BFF_SECRET, null))
        .datadogApiKey(ConfigPropertyReader.readConfigValue(PROP_DATADOG_API_KEY, ENV_DATADOG_API_KEY, null))
        .datadogAppKey(ConfigPropertyReader.readConfigValue(PROP_DATADOG_APP_KEY, ENV_DATADOG_APP_KEY, null))
        .datadogApiUrl(ConfigPropertyReader.readConfigValue(PROP_DATADOG_API_URL, ENV_DATADOG_API_URL,
            DEFAULT_DATADOG_API_URL))
        .datadogLogsQuery(ConfigPropertyReader.readConfigValue(PROP_DATADOG_LOGS_QUERY, ENV_DATADOG_LOGS_QUERY,
            DEFAULT_DATADOG_LOGS_QUERY))
        .datadogLogsEnvironments(ConfigPropertyReader.readConfigValue(PROP_DATADOG_LOGS_ENVIRONMENTS,
            ENV_DATADOG_LOGS_ENVIRONMENTS, DEFAULT_DATADOG_LOGS_ENVIRONMENTS))
        .build();
  }

  /** The roadmap project number; anything that is not a positive integer reads as the default. */
  private static int parseNumber(String raw) {
    try {
      int n = raw == null ? DEFAULT_ROADMAP_NUMBER : Integer.parseInt(raw.trim());
      return n > 0 ? n : DEFAULT_ROADMAP_NUMBER;
    } catch (NumberFormatException e) {
      return DEFAULT_ROADMAP_NUMBER;
    }
  }

  boolean githubEnabled() {
    return githubToken != null && !githubToken.isBlank();
  }

  /** Whether the BFF-only endpoints (roadmap, code search) can be served at all: they need a shared secret. */
  boolean bffSecretConfigured() {
    return bffSecret != null && !bffSecret.isBlank();
  }

  boolean datadogConfigured() {
    return datadogApiKey != null && !datadogApiKey.isBlank() && datadogAppKey != null
        && !datadogAppKey.isBlank();
  }
}
