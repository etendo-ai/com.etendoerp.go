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
package com.etendoerp.go.oauth2;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.openbravo.base.exception.OBException;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;

final class OAuth2ClientPolicy {
  private static final Logger log = LogManager.getLogger(OAuth2ClientPolicy.class);

  private OAuth2ClientPolicy() {
  }

  static Set<String> parseScopes(String scopeStr, Set<String> validScopes) {
    if (scopeStr == null || scopeStr.trim().isEmpty() || validScopes == null) {
      return Collections.emptySet();
    }
    Set<String> scopes = new LinkedHashSet<>(Arrays.asList(scopeStr.trim().split("\\s+")));
    scopes.retainAll(validScopes);
    return scopes;
  }

  static boolean hasUnsupportedScopes(String scopeStr, Set<String> validScopes) {
    if (scopeStr == null || scopeStr.trim().isEmpty()) {
      return false;
    }
    if (validScopes == null) {
      return true;
    }
    Set<String> requestedScopes = new HashSet<>(Arrays.asList(scopeStr.trim().split("\\s+")));
    return !validScopes.containsAll(requestedScopes);
  }

  /**
   * Whether every requested scope is granted by the client's allowed scopes, with the
   * {@code neo:}/{@code etendo:} equivalence of {@link ApiScopes#grants}.
   */
  static boolean isScopeAllowed(Set<String> requested, Set<String> allowed) {
    if (requested == null || allowed == null) {
      return false;
    }
    for (String scope : requested) {
      if (!ApiScopes.grants(allowed, scope)) {
        return false;
      }
    }
    return true;
  }

  static String normalizeClientScopes(String scopeStr, String defaultScopes, Set<String> validScopes) {
    String scopes = normalizeScopeString(scopeStr == null || scopeStr.trim().isEmpty()
        ? defaultScopes
        : scopeStr);
    if (hasUnsupportedScopes(scopes, validScopes)) {
      throw new InvalidScopeException("scope contains unsupported values");
    }
    return scopes;
  }

  static String normalizeScopeString(String scopeStr) {
    if (scopeStr == null || scopeStr.trim().isEmpty()) {
      return "";
    }
    return String.join(" ", scopeStr.trim().split("\\s+"));
  }

  static final class InvalidScopeException extends OBException {
    InvalidScopeException(String message) {
      super(message);
    }
  }

  /** A {@code redirect_uris} entry the server refuses: RFC 7591 {@code invalid_redirect_uri}. */
  static final class InvalidRedirectUriException extends OBException {
    InvalidRedirectUriException(String message) {
      super(message);
    }
  }

  /** Client metadata other than scope or redirects the server refuses: {@code invalid_client_metadata}. */
  static final class InvalidClientMetadataException extends OBException {
    InvalidClientMetadataException(String message) {
      super(message);
    }
  }

  /** Name given to a dynamically registered client that sends none. */
  static final String DEFAULT_CLIENT_NAME = "MCP Client";
  /** Longest {@code client_name} accepted: it is self-declared and shown to operators. */
  static final int MAX_CLIENT_NAME_LENGTH = 100;
  /** Most {@code redirect_uris} one client may register. */
  static final int MAX_REDIRECT_URIS = 10;
  /** Longest single redirect URI accepted. */
  static final int MAX_REDIRECT_URI_LENGTH = 2048;

  /**
   * The {@code client_name} of a dynamic registration, cleaned: control and invisible formatting
   * characters (bidi overrides, zero-width marks) removed and whitespace collapsed, so a name cannot
   * hide text or impersonate another one. Blank yields {@link #DEFAULT_CLIENT_NAME}.
   *
   * @throws InvalidClientMetadataException when the cleaned name exceeds
   *     {@link #MAX_CLIENT_NAME_LENGTH}
   */
  static String normalizeClientName(String raw) {
    String cleaned = raw == null ? ""
        : raw.replaceAll("[\\p{Cc}\\p{Cf}]", " ").replaceAll("\\s+", " ").trim();
    if (cleaned.isEmpty()) {
      return DEFAULT_CLIENT_NAME;
    }
    if (cleaned.codePointCount(0, cleaned.length()) > MAX_CLIENT_NAME_LENGTH) {
      throw new InvalidClientMetadataException(
          "client_name must be at most " + MAX_CLIENT_NAME_LENGTH + " characters");
    }
    return cleaned;
  }

  static String normalizeRedirectUris(JSONArray redirectUris) throws JSONException {
    if (redirectUris == null || redirectUris.length() == 0) {
      throw new OBException("redirect_uris is required");
    }
    if (redirectUris.length() > MAX_REDIRECT_URIS) {
      throw new InvalidRedirectUriException(
          "redirect_uris accepts at most " + MAX_REDIRECT_URIS + " entries");
    }
    for (int i = 0; i < redirectUris.length(); i++) {
      Object entry = redirectUris.get(i);
      if (!(entry instanceof String)) {
        throw new InvalidRedirectUriException("redirect_uris entries must be strings");
      }
      String redirectUri = (String) entry;
      if (redirectUri.length() > MAX_REDIRECT_URI_LENGTH) {
        throw new InvalidRedirectUriException(
            "a redirect URI must be at most " + MAX_REDIRECT_URI_LENGTH + " characters");
      }
      if (!isSafeRedirectUri(redirectUri)) {
        throw new InvalidRedirectUriException(
            "redirect_uris must use https, http://localhost, or http://127.0.0.1,"
                + " without a fragment");
      }
    }
    return redirectUris.toString();
  }

  /**
   * Whether a redirect URI may be registered or used: {@code https} to any host, or {@code http}
   * to a loopback host, and never with a fragment (RFC 6749 §3.1.2).
   */
  static boolean isSafeRedirectUri(String redirectUri) {
    if (redirectUri == null || redirectUri.isEmpty()) {
      return false;
    }
    try {
      java.net.URI uri = new java.net.URI(redirectUri);
      if (uri.getRawFragment() != null) {
        return false;
      }
      String scheme = uri.getScheme();
      String host = uri.getHost();
      if ("https".equalsIgnoreCase(scheme)) {
        return host != null && !host.isEmpty();
      }
      return "http".equalsIgnoreCase(scheme)
          && ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host));
    } catch (java.net.URISyntaxException e) {
      return false;
    }
  }

  /**
   * Checks whether a redirect URI is registered for the client.
   *
   * <p>An exact match always counts. A loopback redirect ({@code http://127.0.0.1} or
   * {@code http://localhost}) also matches a registered loopback URI that differs only in the
   * port: native clients such as Claude Code listen on an ephemeral port chosen per session and
   * register the redirect without it (RFC 8252 §7.3; ETP-6583). Scheme, host, path and query must
   * still be identical, so {@code localhost} does not stand in for {@code 127.0.0.1}.</p>
   *
   * @param redirectUrisJson JSON array string with registered redirect URIs
   * @param redirectUri redirect URI to validate
   * @return {@code true} when the URI is registered for the client
   */
  static boolean isRegisteredRedirectUri(String redirectUrisJson, String redirectUri) {
    if (redirectUri == null || redirectUri.isEmpty()
        || redirectUrisJson == null || redirectUrisJson.isEmpty()) {
      return false;
    }
    try {
      JSONArray redirectUris = new JSONArray(redirectUrisJson);
      for (int i = 0; i < redirectUris.length(); i++) {
        String registered = redirectUris.getString(i);
        if (redirectUri.equals(registered) || sameLoopbackIgnoringPort(registered, redirectUri)) {
          return true;
        }
      }
      return false;
    } catch (JSONException e) {
      log.error("Invalid JSON format for redirect URIs: {}", redirectUrisJson, e);
      return false;
    }
  }

  private static boolean sameLoopbackIgnoringPort(String registered, String requested) {
    java.net.URI a = loopbackUri(registered);
    java.net.URI b = loopbackUri(requested);
    return a != null && b != null
        && a.getHost().equalsIgnoreCase(b.getHost())
        && java.util.Objects.equals(a.getRawPath(), b.getRawPath())
        && java.util.Objects.equals(a.getRawQuery(), b.getRawQuery())
        && a.getRawFragment() == null && b.getRawFragment() == null
        && a.getRawUserInfo() == null && b.getRawUserInfo() == null;
  }

  /** The URI when it is an {@code http} loopback redirect, otherwise {@code null}. */
  private static java.net.URI loopbackUri(String value) {
    try {
      java.net.URI uri = new java.net.URI(value);
      String host = uri.getHost();
      boolean loopback = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host);
      return "http".equalsIgnoreCase(uri.getScheme()) && loopback ? uri : null;
    } catch (java.net.URISyntaxException e) {
      return null;
    }
  }


}
