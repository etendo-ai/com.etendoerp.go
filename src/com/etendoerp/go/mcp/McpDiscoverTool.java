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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.criterion.Order;
import org.hibernate.criterion.Restrictions;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.ui.Window;

import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFSpec;
import com.etendoerp.go.schemaforge.util.NeoAccountingAccessPolicy;
import com.etendoerp.go.schemaforge.util.RoleAccessMatrix;

/**
 * The {@code etendo_discover} tool handler and its spec selection (IMP-53), split out of
 * {@link McpToolRouter} (java:S1448). Called by the router inside its admin-mode block, after the
 * unknown-argument guard and the spec access check have run.
 */
final class McpDiscoverTool {

  private McpDiscoverTool() {
  }

  /**
   * List all active specs the current user can access, or only the ones named by the optional
   * {@code spec} argument (IMP-53). Replicates NeoServlet.handleDiscovery() logic.
   *
   * <p>Access is evaluated over the whole catalog either way: the reachable names are the
   * {@code available} list of the refusal when a requested name is not one of them, and an
   * unreachable spec is refused exactly like a non-existent one, so the narrowed call reveals
   * nothing the full one would not.</p>
   */
  static JSONObject handle(JSONObject arguments) throws Exception {
    OBCriteria<SFSpec> specCriteria = OBDal.getInstance().createCriteria(SFSpec.class);
    specCriteria.add(Restrictions.eq(SFSpec.PROPERTY_ISACTIVE, true));
    specCriteria.add(Restrictions.eq(SFSpec.PROPERTY_SHOWINMCP, true));
    specCriteria.addOrder(Order.asc(SFSpec.PROPERTY_NAME));
    List<SFSpec> allSpecs = specCriteria.list();

    List<SFSpec> reachable = new ArrayList<>();
    for (SFSpec spec : allSpecs) {
      if (McpToolRouterSupport.hasSpecAccess(spec, spec.getSpecType())) {
        reachable.add(spec);
      }
    }
    List<SFSpec> selected = selectSpecs(reachable,
        arguments == null ? null : arguments.opt(McpConstants.PARAM_SPEC));

    JSONArray specsArray = new JSONArray();
    for (SFSpec spec : selected) {
      String specType = spec.getSpecType();
      // ETP-4254: load the included entities ONCE per W spec — the entity summary, the
      // caller-derived primaryEntity (IMP-9/ETP-4601) and the spec-level readOnly marker are
      // all derived from this same list, so none of them costs an extra query.
      // ETP-5648: only the entities this role may see; a spec left with none (all accounting)
      // is not advertised at all.
      List<SFEntity> includedEntities = "W".equals(specType)
          ? McpToolRouterSupport.listIncludedEntities(spec.getId()) : null;
      List<SFEntity> visibleEntities = NeoAccountingAccessPolicy.visibleEntities(includedEntities);
      if (includedEntities != null && !includedEntities.isEmpty() && visibleEntities.isEmpty()) {
        continue;
      }
      specsArray.put(describeSpec(spec, specType, visibleEntities));
    }

    JSONObject result = new JSONObject();
    result.put("specs", specsArray);
    result.put("count", specsArray.length());
    result.put("guidance", McpToolRouterSupport.buildDocsGuidance());
    // ETP-5200: how to build an app link, advertised once per session instead of on every row.
    // Omitted entirely when no public app base URL is configured — see McpRecordUrls.
    JSONObject app = McpRecordUrls.buildAppMetadata();
    if (app != null) {
      result.put(McpRecordUrls.KEY_APP, app);
    }
    return McpToolRouter.wrapAsTextContent(result);
  }

  /**
   * One spec row of the answer: the entity summary, the primary entity and, for a window spec,
   * where the user finds it.
   *
   * @param includedEntities the entities this role may see ({@code null} for a non-W spec)
   */
  private static JSONObject describeSpec(SFSpec spec, String specType,
      List<SFEntity> includedEntities) throws Exception {
    boolean window = "W".equals(specType);
    JSONArray entities = window
        ? McpToolRouterSupport.buildEntitySummaryArray(includedEntities) : null;
    // IMP-9: derived here (not inside buildDiscoverSpec) so that method stays DAL-free —
    // handle() already runs in the live/admin OBContext resolving tab levels needs.
    SFEntity primary = window ? primaryEntity(includedEntities) : null;
    JSONObject specJson = McpToolRouterSupport.buildDiscoverSpec(spec, specType, entities,
        primary != null ? primary.getName() : null, includedEntities);
    addWindowLinks(specJson, spec, specType, primary);
    return specJson;
  }

  /**
   * The root ("header") entity of a window spec, by the criterion of
   * {@link McpToolRouterSupport#resolvePrimaryEntityName(List)}: the first entity on a level-0
   * tab, else the first one.
   *
   * @param entities the spec's included entities, ordered by {@code seqNo}
   * @return the primary entity, or {@code null} when there are none
   */
  static SFEntity primaryEntity(List<SFEntity> entities) {
    if (entities == null || entities.isEmpty()) {
      return null;
    }
    for (SFEntity entity : entities) {
      if (McpToolRouterSupport.isPrimaryTab(entity.getADTab())) {
        return entity;
      }
    }
    return entities.get(0);
  }

  /**
   * ETP-6421: adds where the user finds a window spec — its name in the user's language and its app
   * link — so the agent does not guess a menu path. Each key is omitted when it cannot be resolved,
   * and process and report specs ({@code specType} other than {@code W}) are left untouched.
   * ETP-6365: the name is the header entity's customization one when it declares one
   * ({@code NeoHandler#windowDisplayName}), as the SPA names the window. ETP-6609: a spec the app
   * shows inside a page of another name declares that page in its {@code window} section of
   * {@code MCP_CONFIG} ({@link McpWindowSection}): the link goes to that page, else to the spec name.
   *
   * <p>Only for a spec the user can open as a window ({@link #opensAsWindow}): an API-only spec
   * (a reference window edited inline from another one, a retired log) keeps no link, so the agent
   * never sends a person to a page that does not exist.</p>
   *
   * <p>ETP-6609: every W spec row also says when the session's {@code recordUrlTemplate} does not
   * fit it ({@link McpRecordUrls#addRecordLinkHints}): {@code recordLinks:false} when the app opens
   * none of its records, its own {@code recordUrlTemplate} when they live under another route.</p>
   *
   * @param header the spec's header entity, or {@code null}
   */
  static void addWindowLinks(JSONObject specJson, SFSpec spec, String specType, SFEntity header)
      throws JSONException {
    if (!"W".equals(specType)) {
      return;
    }
    McpRecordUrls.addRecordLinkHints(specJson, spec);
    if (!opensAsWindow(spec)) {
      return;
    }
    String windowName = McpToolTitles.windowNameForSpec(spec, header);
    if (windowName != null) {
      specJson.put(McpToolTitles.KEY_WINDOW_NAME, windowName);
    }
    String windowUrl = McpRecordUrls.buildWindowUrl(McpWindowSection.appPath(spec));
    if (windowUrl != null) {
      specJson.put(McpRecordUrls.KEY_WINDOW_URL, windowUrl);
    }
  }

  /**
   * Whether the user can open a W spec as a window of the app (ETP-6421). The authoritative list is
   * the SPA's menu, which the backend cannot read, so this takes the backend's own record of it:
   * <ul>
   *   <li>a spec backed by an {@code AD_Window} opens when that window is one Etendo GO shows in its
   *   UI ({@link RoleAccessMatrix#isShownInUi}: active and not UI-excluded, the same window set the
   *   role permission matrix lists);</li>
   *   <li>a spec with no {@code AD_Window} is a page the app builds itself (a custom layout such as
   *   {@code not-posted-documents}), so it opens.</li>
   * </ul>
   *
   * @param spec the W spec
   * @return whether the window links apply to it
   */
  static boolean opensAsWindow(SFSpec spec) {
    Window window = spec.getADWindow();
    return window == null || RoleAccessMatrix.isShownInUi(window);
  }

  /**
   * The specs an {@code etendo_discover} call answers with (IMP-53): every reachable spec when no
   * {@code spec} argument was given, otherwise the reachable specs it names, in catalog order.
   *
   * @param reachable the specs this role reaches, in catalog order
   * @param requested the raw {@code spec} argument: absent/blank, a name, or an array of names
   * @return the specs to describe
   * @throws McpRoutingException {@code validation_error} on {@code spec}, naming every requested
   *     name that is not reachable (in request order) and carrying the reachable names
   * @throws JSONException if an array element cannot be read
   */
  static List<SFSpec> selectSpecs(List<SFSpec> reachable, Object requested)
      throws JSONException {
    // Request order, so a refusal naming several unknown specs always lists them the same way.
    Set<String> wanted = new LinkedHashSet<>();
    if (requested instanceof JSONArray) {
      JSONArray names = (JSONArray) requested;
      for (int i = 0; i < names.length(); i++) {
        wanted.add(String.valueOf(names.get(i)).trim());
      }
    } else if (requested != null && requested != JSONObject.NULL) {
      wanted.add(String.valueOf(requested).trim());
    }
    wanted.remove("");
    if (wanted.isEmpty()) {
      return reachable;
    }
    List<String> reachableNames = new ArrayList<>();
    for (SFSpec spec : reachable) {
      reachableNames.add(spec.getName());
    }
    List<String> unknown = new ArrayList<>();
    for (String name : wanted) {
      if (!reachableNames.contains(name)) {
        unknown.add(name);
      }
    }
    if (!unknown.isEmpty()) {
      throw McpRoutingException.unknownDiscoverSpec(unknown, reachableNames);
    }
    List<SFSpec> selected = new ArrayList<>();
    for (SFSpec spec : reachable) {
      if (wanted.contains(spec.getName())) {
        selected.add(spec);
      }
    }
    return selected;
  }
}
