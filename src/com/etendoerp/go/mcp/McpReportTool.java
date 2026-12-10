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

import static com.etendoerp.go.mcp.McpJsonSchema.KEY_REQUIRED;
import static com.etendoerp.go.mcp.McpJsonSchema.buildObjectSchema;
import static com.etendoerp.go.mcp.McpJsonSchema.enumProp;
import static com.etendoerp.go.mcp.McpJsonSchema.numericProp;
import static com.etendoerp.go.mcp.McpJsonSchema.objectProp;
import static com.etendoerp.go.mcp.McpJsonSchema.stringProp;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.criterion.Order;
import org.hibernate.criterion.Restrictions;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.schemaforge.data.SFSpec;
import com.etendoerp.go.schemaforge.util.NeoReportCallability;
import com.etendoerp.go.schemaforge.util.NeoReportContract;
import com.etendoerp.go.schemaforge.util.NeoReportParam;

/**
 * The single report tool, {@code etendo_report} (ETP-6568).
 *
 * <p>It replaces one {@code generate_<report>} tool per report spec, so the tool catalog no longer
 * grows with each report. The report is chosen by the {@code spec} argument; the spec enum holds
 * exactly the specs that used to get a tool (same access gate, same callability gate, see
 * {@link ToolRegistry}). The run itself is unchanged: {@code McpToolRouter#handleReport}.</p>
 *
 * <p>The per-report parameter schema is no longer in {@code tools/list}: the description carries
 * one line per report (spec, title, required parameters), and the full schema comes back from
 * {@code etendo_discover(spec)} and from the 422 of a bad call. All three read it from
 * {@link #parametersSchema}, so they cannot drift apart (IMP-19).</p>
 */
final class McpReportTool {

  /** One report this session can run: its spec name, display title and declared contract. */
  static final class Entry {
    private final String spec;
    private final String title;
    private final NeoReportContract contract;

    Entry(String spec, String title, NeoReportContract contract) {
      this.spec = spec;
      this.title = title;
      this.contract = contract;
    }
  }

  private static final String TYPE_INTEGER = "integer";

  private McpReportTool() {
  }

  /**
   * The one definition of "this report spec is offered to the session": it clears two independent
   * gates (ETP-4596, ETP-4793 / IMP-19). The role must be able to reach it (a process-less report
   * spec gates on its constituent windows via {@code hasReportSpecAccess}), and the spec's NEO-native
   * handler must declare a report contract. The access gate runs first because it is the security
   * one: a spec the role cannot see should not have its handlers looked up. Used by the catalog
   * ({@link ToolRegistry}) and by the router's refusal of a spec that is not a report, so the enum an
   * agent was shown and the specs the call accepts cannot diverge.
   *
   * @param spec the spec, any type
   * @return the entry, or empty when the spec is not a report this role can run
   */
  static java.util.Optional<Entry> entryFor(SFSpec spec) {
    if (!"R".equals(spec.getSpecType()) || !NeoAccessUtils.hasReportSpecAccess(spec, "GET")) {
      return java.util.Optional.empty();
    }
    return NeoReportCallability.resolveReportContract(spec)
        .map(contract -> new Entry(spec.getName(), McpToolTitles.forSpec(spec), contract));
  }

  /**
   * The names of every report this role can run, sorted, for the {@code available} list of a
   * refusal. Same query and gates as the catalog.
   *
   * @return the spec names
   */
  static List<String> reachableSpecNames() {
    OBCriteria<SFSpec> criteria = OBDal.getInstance().createCriteria(SFSpec.class);
    criteria.add(Restrictions.eq(SFSpec.PROPERTY_ISACTIVE, true));
    criteria.add(Restrictions.eq(SFSpec.PROPERTY_SHOWINMCP, true));
    criteria.addOrder(Order.asc(SFSpec.PROPERTY_NAME));
    List<String> names = new ArrayList<>();
    for (SFSpec spec : criteria.list()) {
      if (entryFor(spec).isPresent()) {
        names.add(spec.getName());
      }
    }
    return names;
  }

  /**
   * A JSON-schema map as a {@link JSONObject}, nested maps and lists included. The response
   * sanitiser and the serialiser only know JSON types, so a schema going into a result body goes
   * through here first.
   *
   * @param value a map, list or scalar
   * @return the JSON value ({@link JSONObject}, {@link JSONArray} or the scalar itself)
   * @throws JSONException if a value cannot be represented
   */
  static Object toJson(Object value) throws JSONException {
    if (value instanceof Map) {
      JSONObject json = new JSONObject();
      for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
        json.put(String.valueOf(entry.getKey()), toJson(entry.getValue()));
      }
      return json;
    }
    if (value instanceof List) {
      JSONArray array = new JSONArray();
      for (Object item : (List<?>) value) {
        array.put(toJson(item));
      }
      return array;
    }
    return value;
  }

  /**
   * The definition of {@code etendo_report} for the reports this session can run.
   *
   * @param reports the reachable callable report specs, never empty
   * @return the definition
   */
  static McpToolDefinition definition(List<Entry> reports) {
    List<String> specs = new ArrayList<>();
    StringBuilder lines = new StringBuilder();
    for (Entry report : reports) {
      specs.add(report.spec);
      lines.append("\n- ").append(catalogLine(report));
    }
    String description = "Generate a report from the current data and return it. Read-only: it "
        + "changes nothing. Pass spec (the report), parameters (its inputs) and format. Reports "
        + "this session can run (required parameters in brackets):" + lines
        + "\nThe full parameter list, accepted values and the report's own guidance come from "
        + McpConstants.TOOL_NEO_DISCOVER + " with spec:'<report>'; a call with a missing or unknown "
        + "parameter is refused with that same list.";

    return new McpToolDefinition(McpConstants.TOOL_NEO_REPORT, description, inputSchema(specs));
  }

  /**
   * The input schema of {@code etendo_report}; also what the unknown-argument guard reads its
   * argument names from, so the guard and the published schema cannot drift.
   *
   * @param specs the report specs to offer in the {@code spec} enum
   * @return the schema
   */
  static Map<String, Object> inputSchema(List<String> specs) {
    Map<String, Object> props = new LinkedHashMap<>();
    props.put(McpConstants.PARAM_SPEC, enumProp("The report to generate", specs));
    props.put(McpConstants.PARAM_PARAMETERS, objectProp("Report input parameters; see the "
        + "report's line above and " + McpConstants.TOOL_NEO_DISCOVER + "."));
    props.put(McpConstants.PARAM_FORMAT, stringProp("Output format. Optional: every report "
        + "answers JSON today, which is the default."));
    return buildObjectSchema(props, List.of(McpConstants.PARAM_SPEC));
  }

  /**
   * One catalog line: {@code spec — title [required, parameters]}.
   *
   * @param report the report
   * @return the line, without a leading bullet
   */
  static String catalogLine(Entry report) {
    StringBuilder line = new StringBuilder(report.spec);
    if (report.title != null && !report.title.isBlank() && !report.title.equals(report.spec)) {
      line.append(" - ").append(report.title.trim());
    }
    List<String> required = report.contract.getRequiredParameterNames();
    line.append(required.isEmpty() ? " [no required parameters]"
        : " [" + String.join(", ", required) + "]");
    return line.toString();
  }

  /**
   * The {@code parameters} property of a report: its declared inputs as a JSON schema.
   *
   * <p>The one builder behind the tool answer of {@code etendo_discover}, the 422 of a bad call and
   * the schema the old {@code generate_*} tools published. An empty {@code properties} map is itself
   * a statement, "this report takes no inputs", where an absent one reads as "any object", which is
   * the ambiguity IMP-19 removed; so it is pinned explicitly.</p>
   *
   * @param contract the handler's declared contract
   * @return the schema, with {@code required} only when some parameter is mandatory
   */
  static Map<String, Object> parametersSchema(NeoReportContract contract) {
    Map<String, Object> paramProps = new LinkedHashMap<>();
    for (NeoReportParam param : contract.getParameters()) {
      paramProps.put(param.getName(), reportParamProp(param));
    }
    Map<String, Object> parametersProp = objectProp("Report input parameters", paramProps);
    parametersProp.putIfAbsent(McpConstants.KEY_PROPERTIES, paramProps);
    List<String> requiredParams = contract.getRequiredParameterNames();
    if (!requiredParams.isEmpty()) {
      parametersProp.put(KEY_REQUIRED, requiredParams);
    }
    return parametersProp;
  }

  /**
   * Render one declared report parameter as a JSON-schema property.
   *
   * <p>{@code date} is carried as a string with the expected shape stated in the description:
   * JSON Schema's own {@code format:"date"} is an annotation most MCP clients do not enforce, and
   * IMP-16 traced silent corruption to date values whose shape was never written down where an
   * agent could read it.</p>
   */
  private static Map<String, Object> reportParamProp(NeoReportParam param) {
    String description = param.getDescription();
    if (!param.getAllowedValues().isEmpty()) {
      return enumProp(description, param.getAllowedValues());
    }
    if (NeoReportParam.TYPE_DATE.equals(param.getType())) {
      Map<String, Object> prop = stringProp(description + " Format: yyyy-MM-dd.");
      prop.put("format", "date");
      return prop;
    }
    if (NeoReportParam.TYPE_INTEGER.equals(param.getType())) {
      return numericProp(TYPE_INTEGER, description);
    }
    if (NeoReportParam.TYPE_BOOLEAN.equals(param.getType())) {
      Map<String, Object> prop = new LinkedHashMap<>();
      prop.put("type", "boolean");
      prop.put(McpConstants.KEY_DESCRIPTION, description);
      return prop;
    }
    return stringProp(description);
  }

  /**
   * Check a report call against the handler's declared contract (ETP-4793 / IMP-19).
   *
   * <p>Two things used to fail silently or opaquely. A missing mandatory parameter reached the
   * handler and came back as its own ad-hoc 400 ({@code "dateFrom and dateTo are required"}) —
   * true, but in a shape no agent can branch on, and only for the handlers that bothered to
   * check. An unsupported {@code format} was not checked at all: the argument was declared in the
   * schema and never read, so a request for a PDF was answered with JSON and nothing said so.
   * Both now fail here, in the flat envelope the rest of the MCP surface uses
   * ({@code status}/{@code error}/{@code detail}), before the handler runs.</p>
   *
   * <p>ETP-6568: a refusal about parameters also carries {@code parameters}, the report's input
   * schema, because the per-report schema is no longer in {@code tools/list}. A parameter the
   * contract does not declare is refused only when {@code rejectUnknownParameters} is set, which is
   * the case for {@code etendo_report}; the legacy {@code generate_*} names keep ignoring it.</p>
   *
   * @param contract the handler's declared contract
   * @param params   the {@code parameters} object as submitted
   * @param format   the requested format, may be {@code null}
   * @param rejectUnknownParameters whether a parameter the contract does not declare is an error
   * @return the error body to return, or {@code null} when the request satisfies the contract
   */
  static JSONObject validateRequest(NeoReportContract contract, JSONObject params, String format,
      boolean rejectUnknownParameters) throws JSONException {
    if (!contract.supportsFormat(format)) {
      return unsupportedFormat(contract, format);
    }

    JSONArray missing = new JSONArray();
    for (String name : contract.getRequiredParameterNames()) {
      // An empty string is as absent as a missing key here: every handler reads these with
      // optString(name, "") and treats "" as unset, so accepting it would only move the failure
      // back into the handler's own error path.
      if (StringUtils.isBlank(params.optString(name, ""))) {
        missing.put(name);
      }
    }
    JSONArray unknown = rejectUnknownParameters ? undeclared(contract, params) : new JSONArray();
    if (missing.length() == 0 && unknown.length() == 0) {
      return null;
    }

    String detail = "Missing required and unknown report parameters";
    if (missing.length() == 0) {
      detail = "Unknown report parameters";
    } else if (unknown.length() == 0) {
      detail = "Missing required report parameters";
    }
    JSONObject error = new JSONObject();
    error.put(McpConstants.KEY_STATUS, McpConstants.STATUS_UNPROCESSABLE);
    error.put(McpConstants.KEY_ERROR, McpConstants.ERROR_VALIDATION);
    error.put(McpConstants.KEY_DETAIL, detail);
    if (missing.length() > 0) {
      error.put("missingParameters", missing);
    }
    if (unknown.length() > 0) {
      error.put("unknownParameters", unknown);
    }
    error.put(McpConstants.KEY_HINT, rejectUnknownParameters
        ? "'parameters' in this answer is the report's input schema: the names, types and accepted "
            + "values. Nothing was run; retry with names from it."
        : "These are declared in this tool's parameters schema, with their expected "
            + "types and accepted values.");
    error.put(McpConstants.PARAM_PARAMETERS, toJson(parametersSchema(contract)));
    return error;
  }

  private static JSONObject unsupportedFormat(NeoReportContract contract, String format)
      throws JSONException {
    JSONObject error = new JSONObject();
    error.put(McpConstants.KEY_STATUS, McpConstants.STATUS_UNPROCESSABLE);
    error.put(McpConstants.KEY_ERROR, McpConstants.ERROR_VALIDATION);
    error.put(McpConstants.KEY_DETAIL,
        "Output format '" + format + "' is not served by this report");
    error.put(McpConstants.PARAM_FIELD, McpConstants.PARAM_FORMAT);
    error.put("supportedFormats", new JSONArray(contract.getFormats()));
    error.put(McpConstants.KEY_HINT, "Etendo returns report data as JSON; it does not render documents. "
        + "Omit 'format' or pass '" + contract.getDefaultFormat() + "'.");
    return error;
  }

  private static JSONArray undeclared(NeoReportContract contract, JSONObject params) {
    JSONArray unknown = new JSONArray();
    Iterator<String> keys = params.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      if (contract.findParameter(key).isEmpty()) {
        unknown.put(key);
      }
    }
    return unknown;
  }

  /**
   * Refuses an {@code etendo_report} call whose {@code spec} is missing or is not a report this role
   * can run (ETP-6568), with the list of the reports it can. The spec enum of the published tool
   * holds exactly those names ({@link #entryFor}); this is the same check at call time. A window
   * spec, an unknown name and a report the role cannot reach are deliberately indistinguishable, as
   * they are for {@code etendo_discover(spec)}. Any other tool passes untouched.
   *
   * @param toolName the tool being called
   * @param specName the {@code spec} argument, may be {@code null}
   */
  static void requireCallableReport(String toolName, String specName) {
    if (!McpConstants.TOOL_NEO_REPORT.equals(toolName)) {
      return;
    }
    if (StringUtils.isBlank(specName)) {
      throw McpRoutingException.missingArgument("'" + McpConstants.PARAM_SPEC + "' is required",
          McpConstants.PARAM_SPEC);
    }
    SFSpec spec;
    try {
      spec = McpToolRouterSupport.findActiveSpecByName(specName);
    } catch (RuntimeException e) {
      spec = null;
    }
    if (spec == null || entryFor(spec).isEmpty()) {
      throw McpRequestRefusals.unknownReport(specName, reachableSpecNames());
    }
  }

  /**
   * Adds to an {@code etendo_discover} spec entry how to call the report: the tool, its
   * {@code spec} argument and, when the handler declares a contract, the full input schema and the
   * formats (ETP-4257, ETP-6568).
   *
   * @param specObj the entry being built
   * @param spec    a callable report spec
   * @throws JSONException when the entry cannot be written
   */
  static void putDiscoverEntry(JSONObject specObj, SFSpec spec) throws JSONException {
    // The report's full input schema is here, no longer in tools/list: the same builder as the 422
    // of a bad etendo_report call.
    specObj.put("reportTool", McpConstants.TOOL_NEO_REPORT);
    specObj.put("reportArguments", new JSONObject().put(McpConstants.PARAM_SPEC, spec.getName()));
    Optional<NeoReportContract> contract = NeoReportCallability.resolveReportContract(spec);
    if (contract.isPresent()) {
      specObj.put("reportParameters", toJson(parametersSchema(contract.get())));
      specObj.put("formats", new JSONArray(contract.get().getFormats()));
    }
  }
}
