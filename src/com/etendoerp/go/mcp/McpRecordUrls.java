/*
 *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance
 * with the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 *************************************************************************
 */
package com.etendoerp.go.mcp;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.common.PublicUrlResolver;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * Builds Etendo Go application links for records reached through the MCP (ETP-5200, resolved in
 * ETP-5184).
 *
 * <p>Until this existed the MCP emitted no URL at all, so an agent asked for "the link to that
 * order" had to invent one — and did, guessing the legacy backoffice
 * {@code /etendo/?tabId=&recordId=} shape, which on a Go deployment is a different application
 * altogether. The React router (schema_forge {@code runtime-routes.jsx}) resolves a record at
 * {@code :windowName/:recordId}, where {@code windowName} is the kebab-case spec name — the very
 * string the MCP already takes as its {@code spec} argument. No translation is needed; the link is
 * just {@code baseUrl + "/" + spec + "/" + id}.</p>
 *
 * <p>Two rules keep the links honest:</p>
 * <ol>
 *   <li><b>No configured base, no link.</b> The base comes from
 *       {@link PublicUrlResolver#resolveConfiguredAppBaseUrl()} ({@code etendo.go.app.baseUrl} /
 *       {@code ETGO_APP_BASE_URL}) and from nowhere else. The tempting fallback —
 *       {@code context.url} — is the <em>internal</em> Tomcat address, and using it is exactly what
 *       produced {@code http://localhost:8080/...} instead of {@code http://localhost:3100/...} for
 *       the image-upload URL in ETP-5184. A wrong link is worse than no link, because an agent
 *       publishes it either way and only the human discovers it is dead.</li>
 *   <li><b>Only a spec's primary entity has a route.</b> A line record has no page of its own, so it
 *       gets no {@code url}; the agent is meant to link to its header instead.</li>
 *   <li><b>Only a page that opens the record (ETP-6609).</b> A spec the app does not show as a
 *       window, or shows in a page that ignores the record id, gets no {@code url}; a spec shown
 *       under another route links its records there ({@link #recordRoute}).</li>
 * </ol>
 *
 * <p>The template is advertised once per session by {@code etendo_discover} rather than repeated on
 * every row: it costs a couple of dozen tokens once and lets the agent build a link for any record
 * it ever sees, including the rows of a 100-record {@code etendo_list} that deliberately carries
 * none.</p>
 */
public final class McpRecordUrls {

  private static final Logger log = LogManager.getLogger(McpRecordUrls.class);

  /** Key holding the app metadata block inside the {@code etendo_discover} result. */
  static final String KEY_APP = "app";
  /** Key holding the resolved public base URL of the Etendo Go app. */
  static final String KEY_BASE_URL = "baseUrl";
  /** Key holding the record URL template. */
  static final String KEY_RECORD_URL_TEMPLATE = "recordUrlTemplate";
  /** Key holding a single record's link in a {@code etendo_get} / {@code etendo_create} result. */
  static final String KEY_URL = "url";
  /** Key holding what a record link is for, next to {@link #KEY_URL} (ETP-5850). */
  static final String KEY_URL_NOTE = "urlNote";

  /** Key holding a window spec's link in the {@code etendo_discover} result. */
  static final String KEY_WINDOW_URL = "windowUrl";
  /**
   * Key a W spec row of {@code etendo_discover} carries, set to {@code false}, when the app opens
   * none of its records (ETP-6609): {@link #RECORD_URL_TEMPLATE} does not apply to it.
   */
  static final String KEY_RECORD_LINKS = "recordLinks";

  private static final String KEY_DATA = "data";
  private static final String KEY_ID = "id";

  /** The shape of a record link, in the placeholder form an agent can fill in itself. */
  static final String RECORD_URL_TEMPLATE = "{baseUrl}/{spec}/{id}";

  /**
   * ETP-5850: asked for "the portal link of customer X, to send it by WhatsApp", the agent handed
   * over the contact's record url every time: it opens only after logging in to the app, so the
   * customer gets a dead link. The note says what the url is for, where the agent reads it.
   */
  static final String URL_NOTE = "Opens this record in the Etendo Go app, for its users only "
      + "(login required). Never send it to a customer or supplier: to share documents with a "
      + "customer, use the portal link (contacts action portalLink).";

  static final String APP_HINT = "Build a link to any record as " + RECORD_URL_TEMPLATE
      + ", where {spec} is the spec name you pass to the tools and {id} is the record id. "
      + "Only a window spec (type W) has record pages, and only its primaryEntity — link a line "
      + "record to its header. A spec row with its own recordUrlTemplate uses that one instead; "
      + "a row with recordLinks:false has no record pages, so link its window (windowUrl) instead. "
      + "These links open only for users of the app (login required): never send one to a "
      + "customer or supplier; a customer's link to their documents is the contacts action "
      + "portalLink.";

  private McpRecordUrls() {
  }

  /**
   * Describes how record links are built, for {@code etendo_discover} to advertise once per session.
   *
   * @return the app metadata object, or {@code null} when no public app base URL is configured —
   *     in which case the caller must omit the key entirely rather than guess a base
   * @throws JSONException never in practice (every value is a plain string)
   */
  static JSONObject buildAppMetadata() throws JSONException {
    String baseUrl = PublicUrlResolver.resolveConfiguredAppBaseUrl();
    if (StringUtils.isBlank(baseUrl)) {
      return null;
    }
    JSONObject app = new JSONObject();
    app.put(KEY_BASE_URL, baseUrl);
    app.put(KEY_RECORD_URL_TEMPLATE, RECORD_URL_TEMPLATE);
    app.put(McpConstants.KEY_HINT, APP_HINT);
    return app;
  }

  /**
   * Builds the Etendo Go link for one record.
   *
   * @param route    the route the app opens the spec's records at ({@link #recordRoute})
   * @param recordId the record id
   * @return the absolute record URL, or {@code null} when the app base URL is not configured or
   *     either argument is blank
   */
  static String buildRecordUrl(String route, String recordId) {
    if (StringUtils.isAnyBlank(route, recordId)) {
      return null;
    }
    String baseUrl = PublicUrlResolver.resolveConfiguredAppBaseUrl();
    if (StringUtils.isBlank(baseUrl)) {
      return null;
    }
    return PublicUrlResolver.appendPath(baseUrl, route + "/" + recordId);
  }

  /**
   * The route the app opens a spec's records at (ETP-6609): its spec name, or the page its
   * {@code window} section of {@code MCP_CONFIG} declares. Total: a lookup failure yields no link.
   *
   * @param spec the spec, may be {@code null}
   * @return the route, or {@code null} when the app opens none of the spec's records
   */
  static String recordRoute(SFSpec spec) {
    try {
      return McpWindowSection.recordPath(spec);
    } catch (RuntimeException e) {
      log.debug("Could not resolve the record route of spec '{}'",
          spec == null ? null : spec.getName(), e);
      return null;
    }
  }

  /**
   * ETP-6609: tells the agent, on a W spec row of {@code etendo_discover}, when the session-wide
   * {@link #RECORD_URL_TEMPLATE} does not fit the spec: {@code recordLinks:false} when the app opens
   * none of its records, or the spec's own {@code recordUrlTemplate} when its records live under
   * another route. Nothing when no app base URL is configured: there is no template then.
   *
   * @param specJson the spec row, mutated in place
   * @param spec     the W spec
   * @throws JSONException never in practice (plain values)
   */
  static void addRecordLinkHints(JSONObject specJson, SFSpec spec) throws JSONException {
    if (StringUtils.isBlank(PublicUrlResolver.resolveConfiguredAppBaseUrl())) {
      return;
    }
    String route = recordRoute(spec);
    if (route == null) {
      specJson.put(KEY_RECORD_LINKS, false);
    } else if (!route.equals(spec.getName())) {
      specJson.put(KEY_RECORD_URL_TEMPLATE, "{baseUrl}/" + route + "/{id}");
    }
  }

  /**
   * Builds the Etendo Go link to a spec's window.
   *
   * @param path the window's route in the app: the spec name, or the page its {@code window}
   *     section of {@code MCP_CONFIG} declares ({@link McpWindowSection#appPath})
   * @return the absolute window URL, or {@code null} when the app base URL is not configured or
   *     the path is blank
   */
  static String buildWindowUrl(String path) {
    if (StringUtils.isBlank(path)) {
      return null;
    }
    String baseUrl = PublicUrlResolver.resolveConfiguredAppBaseUrl();
    if (StringUtils.isBlank(baseUrl)) {
      return null;
    }
    return PublicUrlResolver.appendPath(baseUrl, path);
  }

  /**
   * Adds a {@code url} to a flattened single-record result, when one can be built.
   *
   * <p>Silently does nothing when the entity is not the spec's primary one, when the app opens none
   * of the spec's records ({@link #recordRoute}), when no base URL is configured, or when no record
   * id could be determined — all ordinary states, not errors, and none of them should cost the
   * agent a failed call.</p>
   *
   * @param flatResult      the flattened {@code etendo_get} / {@code etendo_create} result, mutated in
   *                        place; {@code null} is tolerated
   * @param spec            the spec
   * @param recordId        the record id, or {@code null} to read it back from {@code flatResult}
   * @param isPrimaryEntity whether the addressed entity is the spec's header-level entity
   * @throws JSONException never in practice (the added value is a plain string)
   */
  static void addRecordUrl(JSONObject flatResult, SFSpec spec, String recordId,
      boolean isPrimaryEntity) throws JSONException {
    if (flatResult == null || !isPrimaryEntity) {
      return;
    }
    String id = StringUtils.isNotBlank(recordId) ? recordId : extractRecordId(flatResult);
    String url = buildRecordUrl(recordRoute(spec), id);
    if (url != null) {
      flatResult.put(KEY_URL, url);
      flatResult.put(KEY_URL_NOTE, URL_NOTE);
    }
  }

  /**
   * Reads the record id back out of a flattened single-record result.
   *
   * <p>Needed by {@code etendo_create}, where the id is assigned by the database and therefore only
   * exists in the response.</p>
   *
   * @param flatResult the flattened result
   * @return the id of the first returned record, or {@code null} when the result carries none
   */
  static String extractRecordId(JSONObject flatResult) {
    if (flatResult == null) {
      return null;
    }
    JSONArray data = flatResult.optJSONArray(KEY_DATA);
    if (data == null || data.length() == 0) {
      return null;
    }
    JSONObject first = data.optJSONObject(0);
    return first == null ? null : StringUtils.trimToNull(first.optString(KEY_ID, null));
  }

  /**
   * ETP-5852: {@code etendo_get} answers one record as an object, {@code {"data":{…}}}, not the
   * one-element array the core read produces. Agents asked whether more than one record could come
   * back for one id. Only a one-element array is unwrapped; any other shape is returned as is.
   * Called after {@link #extractRecordId} and the url, which read the array form.
   *
   * @param flat the flattened single-record result; mutated in place
   * @return {@code flat}
   */
  static JSONObject unwrapSingleRecord(JSONObject flat) throws JSONException {
    if (flat == null) {
      return null;
    }
    JSONArray data = flat.optJSONArray(KEY_DATA);
    if (data != null && data.length() == 1 && data.optJSONObject(0) != null) {
      flat.put(KEY_DATA, data.getJSONObject(0));
    }
    return flat;
  }

  /**
   * ETP-5945 (in ETP-5852): adds the record {@code url} to each committed create of an
   * {@code etendo_batch} envelope ({@code operations:[{id, ok, recordId}]}), as
   * {@code etendo_create} answers it — only for an op on its spec's primary entity, and only when
   * the app base URL is configured. The spec and entity of each op are read from the request.
   *
   * @param envelope the batch outcome, mutated in place; {@code null} is tolerated
   * @param requested the operations as sent ({@code id}, {@code spec}, {@code entity})
   */
  static void addBatchUrls(JSONObject envelope, JSONArray requested) throws JSONException {
    JSONArray done = envelope == null ? null : envelope.optJSONArray("operations");
    if (done == null || requested == null
        || StringUtils.isBlank(PublicUrlResolver.resolveConfiguredAppBaseUrl())) {
      return;
    }
    Map<String, JSONObject> byId = indexById(requested);
    Map<String, Optional<String>> routes = new HashMap<>();
    for (int i = 0; i < done.length(); i++) {
      JSONObject result = done.optJSONObject(i);
      JSONObject op = result == null ? null : byId.get(result.optString(KEY_ID));
      String recordId = result == null ? null : result.optString("recordId", null);
      if (op != null && StringUtils.isNotBlank(recordId)) {
        addBatchUrl(result, op, recordId, routes);
      }
    }
  }

  private static Map<String, JSONObject> indexById(JSONArray requested) {
    Map<String, JSONObject> byId = new HashMap<>();
    for (int i = 0; i < requested.length(); i++) {
      JSONObject op = requested.optJSONObject(i);
      if (op != null) {
        byId.put(op.optString(KEY_ID), op);
      }
    }
    return byId;
  }

  /** Puts the url on one committed op when its entity is the spec's primary one. */
  private static void addBatchUrl(JSONObject result, JSONObject op, String recordId,
      Map<String, Optional<String>> routes) throws JSONException {
    String spec = op.optString("spec");
    String entity = op.optString("entity");
    String route = routes.computeIfAbsent(spec + "/" + entity,
        k -> Optional.ofNullable(primaryRecordRoute(spec, entity))).orElse(null);
    String url = buildRecordUrl(route, recordId);
    if (url != null) {
      result.put(KEY_URL, url);
    }
  }

  /** The record route of the spec when the entity is its primary one, else {@code null}. */
  private static String primaryRecordRoute(String specName, String entityName) {
    try {
      SFSpec spec = McpToolRouterSupport.findActiveSpecByName(specName);
      SFEntity entity = McpToolRouterSupport.findIncludedEntity(spec.getId(), entityName);
      return McpToolRouterSupport.isPrimaryTab(entity.getADTab()) ? recordRoute(spec) : null;
    } catch (RuntimeException e) {
      return null;
    }
  }
}
