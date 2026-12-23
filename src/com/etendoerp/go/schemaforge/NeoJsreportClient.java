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
 * All portions are Copyright © 2021–2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;

import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.common.ConfigPropertyReader;

/**
 * Renders a trusted server manifest with an explicitly configured private service.
 * The public application URL is never a renderer. Redirects are disabled so neither
 * the service credential nor a document can be forwarded to another destination.
 */
public class NeoJsreportClient {

  /** Openbravo/system property for the private renderer origin. */
  public static final String URL_PROPERTY = "etgo.jsreport.url";
  /** Environment variable for the private renderer origin. */
  public static final String URL_ENV = "JSREPORT_URL";
  static final String USER_PROPERTY = "etgo.jsreport.username";
  static final String PASSWORD_PROPERTY = "etgo.jsreport.password";
  static final String REPORT_PATH = "/api/report";

  static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
  static final Duration RENDER_TIMEOUT = Duration.ofSeconds(30);

  private final HttpClient http;

  /** The production client. */
  public NeoJsreportClient() {
    this(buildHttpClient());
  }

  /**
   * The production client. HTTP/1.1, as the manifest fetch: the default HTTP/2 sends an h2c Upgrade
   * over plain http, which a dev server may swallow (see {@code NeoPrintableTemplates}).
   */
  static HttpClient buildHttpClient() {
    return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
  }

  NeoJsreportClient(HttpClient http) {
    this.http = http;
  }

  /** A render that produced no PDF: unreachable service, non-2xx answer, timeout or a non-PDF body. */
  public static class RenderException extends Exception {
    private static final long serialVersionUID = 1L;
    private final int httpStatus;

    RenderException(String message) {
      this(message, 0);
    }

    RenderException(String message, int httpStatus) {
      super(message);
      this.httpStatus = httpStatus;
    }

    RenderException(String message, Throwable cause) {
      super(message, cause);
      this.httpStatus = 0;
    }

    /** @return jsreport's HTTP status, or 0 when no answer came back */
    public int getHttpStatus() {
      return httpStatus;
    }
  }

  /** @return the explicitly configured private origin, or null when unavailable or invalid. */
  public static String baseUrl() {
    return privateOrigin(ConfigPropertyReader.readConfigValue(URL_PROPERTY, URL_ENV, null));
  }

  static boolean isConfigured() {
    return baseUrl() != null && authorization() != null;
  }

  /**
   * Accept a service name, private DNS suffix, loopback or a private address.
   * This allowlist matches the Node client. Network policy must additionally confine
   * the renderer and its clients to the intended private service network.
   */
  static String privateOrigin(String value) {
    if (value == null || value.contains("%")) {
      return null;
    }
    try {
      URI uri = URI.create(value);
      String host = uri.getHost();
      if (host == null || !isOrigin(uri) || !isPrivateHost(host.toLowerCase(Locale.ROOT))) {
        return null;
      }
      return uri.getScheme() + "://" + uri.getRawAuthority();
    } catch (IllegalArgumentException | UnknownHostException invalid) {
      // Parsing exceptions may contain credentials embedded in an invalid URL.
      return null;
    }
  }

  private static boolean isOrigin(URI uri) {
    return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
        && uri.getUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null
        && (uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))
        && !uri.getRawAuthority().endsWith(":") && uri.getPort() != 0 && uri.getPort() <= 65535;
  }

  private static boolean isPrivateHost(String host) throws UnknownHostException {
    if (host.startsWith("[")) {
      // URI has already validated the bracketed literal, so this never performs a DNS lookup.
      InetAddress address = InetAddress.getByName(host);
      byte[] bytes = address.getAddress();
      return bytes.length == 16 && (address.isLoopbackAddress() || (bytes[0] & 0xfe) == 0xfc);
    }
    if (host.matches("[0-9.]+")) {
      if (host.chars().filter(c -> c == '.').count() != 3) {
        return false;
      }
      InetAddress address = InetAddress.getByName(host);
      return host.equals(address.getHostAddress())
          && (address.isLoopbackAddress() || address.isSiteLocalAddress());
    }
    return (!host.contains(".") && !host.matches("0x[0-9a-f]+"))
        || host.endsWith(".internal") || host.endsWith(".local");
  }

  private static String authorization() {
    String user = ConfigPropertyReader.readConfigValue(USER_PROPERTY, "JSREPORT_USERNAME", null);
    String password = ConfigPropertyReader.readConfigValue(PASSWORD_PROPERTY, "JSREPORT_PASSWORD", null);
    if (invalidCredential(user) || user.contains(":") || invalidCredential(password)) {
      return null;
    }
    return "Basic " + Base64.getEncoder().encodeToString(
        (user + ":" + password).getBytes(StandardCharsets.UTF_8));
  }

  private static boolean invalidCredential(String value) {
    return value == null || value.isBlank() || value.chars().anyMatch(Character::isISOControl);
  }

  /**
   * Renders a trusted payload into PDF bytes.
   *
   * @param payload {@code {template:{content, engine, recipe, helpers, chrome}, data:{css, ...}}}
   * @return the PDF bytes
   * @throws RenderException when no PDF came back
   */
  public byte[] render(JSONObject payload) throws RenderException {
    String base = baseUrl();
    String auth = authorization();
    if (base == null || auth == null) {
      throw new RenderException("Private jsreport service is not configured");
    }
    HttpRequest request = HttpRequest.newBuilder(URI.create(base + REPORT_PATH))
        .header("Authorization", auth)
        .timeout(RENDER_TIMEOUT)
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8))
        .build();
    HttpResponse<byte[]> response;
    try {
      response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
    } catch (IOException e) {
      throw new RenderException("jsreport unreachable: " + e.getClass().getSimpleName(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new RenderException("jsreport render interrupted", e);
    }
    byte[] body = response.body();
    int status = response.statusCode();
    if (status != 200) {
      // The status only: jsreport's error body echoes the template and the document's data.
      throw new RenderException("jsreport answered " + status, status);
    }
    if (!isPdf(body)) {
      throw new RenderException("jsreport answered something that is not a PDF");
    }
    return body;
  }

  /** The {@code %PDF-} magic: a proxy answering an HTML page with 200 must not become a "PDF". */
  static boolean isPdf(byte[] body) {
    return body != null && body.length > 5 && body[0] == '%' && body[1] == 'P' && body[2] == 'D'
        && body[3] == 'F' && body[4] == '-';
  }
}
