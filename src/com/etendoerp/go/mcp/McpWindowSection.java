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
package com.etendoerp.go.mcp;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * The {@code window} section of {@code MCP_CONFIG}: where the app shows a window spec and its
 * records, when that is not the page named after the spec (ETP-6609).
 *
 * <h2>Shape</h2>
 * <pre>
 * {
 *   "window": {
 *     "path":    "fiscal-config",
 *     "name":    "ETGO_FiscalConfigWindowName",
 *     "records": false,
 *     "reason":  "the app shows SII Configuration inside its Fiscal Configuration page"
 *   }
 * }
 * </pre>
 *
 * <p><b>Why it exists.</b> {@code etendo_discover} links a window spec at
 * {@code {app base URL}/{spec name}}, and a record at {@code {app base URL}/{spec name}/{id}},
 * because the app routes a window by its spec name. A spec whose window the app shows inside a page
 * of another name breaks that rule: {@code sii-config} and {@code sii-monitor} were linked to
 * {@code /sii-config} and {@code /sii-monitor}, which the app does not serve, while the user finds
 * them in "Configuración Fiscal" ({@code /fiscal-config}) and "Monitor Fiscal"
 * ({@code /fiscal-monitor}). And a page may open without opening the record its URL names: those
 * two pages ignore the record id, as do the pages a spec redirects to. The app's routes live in its
 * own menu, which the backend cannot read, so the spec declares its page here instead of shared code
 * naming it.</p>
 *
 * <h2>Rules</h2>
 * <ul>
 *   <li>{@code path} is the page's route relative to the app base URL, as the app's menu declares
 *       it: no leading slash, no scheme. It replaces the spec name in {@code windowUrl} and in the
 *       record links.</li>
 *   <li>{@code name} is the key of the page's name in the module's message catalog
 *       ({@link NeoMessageText}), resolved in the request language. It replaces the AD window name
 *       in {@code windowName}, unless the header customization names the window
 *       ({@code NeoHandler#windowDisplayName}). A key no source resolves is ignored, so the agent
 *       never reads a raw key as a name.</li>
 *   <li>{@code records} — a JSON boolean; {@code false} says the page does not open a record by
 *       its id, so the spec's records get no link ({@link #recordPath}).</li>
 *   <li>At least one of {@code path}, {@code name} and {@code records} is required, and
 *       {@code reason} is mandatory: every row of this section asserts the spec name is not where
 *       the user finds the window or its records.</li>
 *   <li>Read at spec level only ({@link McpEntityConfig#forSpec}): the window belongs to the
 *       spec.</li>
 *   <li>Fails closed: when the spec's configuration is unusable there is no {@code windowUrl} and
 *       no record link, as a wrong link is worse than none.</li>
 * </ul>
 */
final class McpWindowSection {

  /** The section name inside {@code MCP_CONFIG}. */
  static final String NAME = "window";

  static final String KEY_PATH = "path";
  static final String KEY_NAME = "name";
  static final String KEY_RECORDS = "records";
  static final String KEY_REASON = "reason";

  private static final Set<String> ALLOWED_KEYS =
      Set.of(KEY_PATH, KEY_NAME, KEY_RECORDS, KEY_REASON);

  /** A route relative to the app base URL: no leading slash, no scheme, no blanks. */
  private static final Pattern RELATIVE_PATH = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._~/?=&%-]*");

  private static final McpConfigSection DECLARATION = McpConfigSection.of(NAME, ALLOWED_KEYS,
      McpConfigSection.Merge.REPLACE, McpWindowSection::validate);

  private McpWindowSection() {
  }

  /**
   * The registrable declaration of this section.
   *
   * @return the section, with its allowed keys, {@code REPLACE} merge and validator
   */
  static McpConfigSection declaration() {
    return DECLARATION;
  }

  /**
   * Validate a {@code window} body on its own terms.
   *
   * @param body the section body
   * @return the problems found, empty when the body is usable
   */
  static List<String> validate(JSONObject body) {
    List<String> problems = new ArrayList<>();
    if (!body.has(KEY_PATH) && !body.has(KEY_NAME) && !body.has(KEY_RECORDS)) {
      problems.add("names none of " + KEY_PATH + ", " + KEY_NAME + ", " + KEY_RECORDS
          + " - declare at least one, or remove the section");
    }
    if (body.has(KEY_PATH) && !isRelativePath(body.opt(KEY_PATH))) {
      problems.add(KEY_PATH + " must be the page route relative to the app base URL (e.g. "
          + "\"fiscal-config\": no leading slash, no scheme), not " + body.opt(KEY_PATH));
    }
    if (body.has(KEY_NAME) && !(body.opt(KEY_NAME) instanceof String
        && StringUtils.isNotBlank((String) body.opt(KEY_NAME)))) {
      problems.add(KEY_NAME + " must be a message key, not " + body.opt(KEY_NAME));
    }
    if (body.has(KEY_RECORDS) && !(body.opt(KEY_RECORDS) instanceof Boolean)) {
      problems.add(KEY_RECORDS + " must be a JSON boolean (false: the page opens no record by id), "
          + "not " + body.opt(KEY_RECORDS));
    }
    if (StringUtils.isBlank(body.optString(KEY_REASON, null))) {
      problems.add(KEY_REASON + " is required, so every relocated window is auditable");
    }
    return problems;
  }

  private static boolean isRelativePath(Object path) {
    return path instanceof String && RELATIVE_PATH.matcher((String) path).matches()
        && !((String) path).contains("//");
  }

  /**
   * The route the app shows the spec's window at: the declared {@code path}, else the spec name.
   *
   * @param spec the window spec
   * @return the route relative to the app base URL, or {@code null} when the spec's
   *     {@code MCP_CONFIG} is unusable (no link rather than a guessed one)
   */
  static String appPath(SFSpec spec) {
    McpEntityConfig.Resolved resolved = McpEntityConfig.forSpec(spec);
    if (!resolved.isUsable()) {
      // McpEntityConfig already logged the problems.
      return null;
    }
    String declared = resolved.section(NAME)
        .map(body -> StringUtils.trimToNull(body.optString(KEY_PATH, null)))
        .orElse(null);
    return declared != null ? declared : spec.getName();
  }

  /**
   * The route the app opens one of the spec's records at, as {@code {route}/{id}}: the window's
   * route ({@link #appPath}) when the spec is a window the app shows
   * ({@link McpDiscoverTool#opensAsWindow}) and its section does not say {@code records:false}.
   *
   * @param spec the spec
   * @return the route relative to the app base URL, or {@code null} when the app opens none of the
   *     spec's records: not a window spec, an API-only window, a page that ignores the record id,
   *     or an unusable {@code MCP_CONFIG}
   */
  static String recordPath(SFSpec spec) {
    if (spec == null || !"W".equals(spec.getSpecType()) || !McpDiscoverTool.opensAsWindow(spec)) {
      return null;
    }
    McpEntityConfig.Resolved resolved = McpEntityConfig.forSpec(spec);
    if (!resolved.isUsable() || resolved.section(NAME)
        .map(body -> Boolean.FALSE.equals(body.opt(KEY_RECORDS))).orElse(false)) {
      return null;
    }
    return appPath(spec);
  }

  /**
   * The name the spec's {@code window} section gives its page, in the request language.
   *
   * @param spec the window spec
   * @return the name, or {@code null} when the section declares none, the configuration is
   *     unusable, or no source resolves the key
   */
  static String declaredName(SFSpec spec) {
    McpEntityConfig.Resolved resolved = McpEntityConfig.forSpec(spec);
    if (!resolved.isUsable()) {
      return null;
    }
    String key = resolved.section(NAME)
        .map(body -> StringUtils.trimToNull(body.optString(KEY_NAME, null)))
        .orElse(null);
    if (key == null) {
      return null;
    }
    String text = StringUtils.trimToNull(NeoMessageText.text(key));
    // NeoMessageText answers the key itself when no source has it.
    return text == null || key.equals(text) ? null : text;
  }
}
