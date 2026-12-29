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


package com.etendoerp.go.inboundmail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

import javax.servlet.http.HttpServletRequest;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.common.GoRuntimeProperties;
import com.etendoerp.go.inboundmail.InboundMailStore.Organization;
import com.etendoerp.go.schemaforge.InvoiceInboxFlag;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;

/** Authenticated organization settings and the bounded Invoice Inbox mail audit history. */
public final class InvoiceMailSettingsEndpoint {
  private static final Logger LOG = LogManager.getLogger(InvoiceMailSettingsEndpoint.class);
  private static final int MAX_SENDERS = 100;
  private static final int MAX_BODY = 32 * 1024;
  private static final String ENABLED = "enabled";
  private static final String ADDRESS = "address";
  private static final String LOCAL_PART = "localPart";
  private static final String SENDERS = "senders";

  /**
   * Returns or updates mail settings for the active session organization only.
   *
   * @param request authenticated NEO request
   * @return the settings and bounded history, or an HTTP error response
   * @throws IOException if the request body cannot be read
   */
  public NeoResponse handle(HttpServletRequest request) throws IOException {
    String method = request.getMethod();
    boolean write = "PUT".equals(method);
    if (!"GET".equals(method) && !write) {
      return NeoResponse.error(405, "Invoice mail settings support GET and PUT");
    }
    if (!InvoiceInboxFlag.isEnabled()) {
      return NeoResponse.error(403, "Invoice Inbox is disabled");
    }
    OBContext context = OBContext.getOBContext();
    if (!authorized(context, request.getParameter("orgId"), write)) {
      return NeoResponse.error(403, "Not allowed to administer mail for this organization");
    }
    Organization scope = new Organization(context.getCurrentClient().getId(),
        context.getCurrentOrganization().getId());
    try {
      int offset = write ? 0 : historyOffset(request.getParameter("historyOffset"));
      Connection connection = OBDal.getInstance().getConnection(false);
      String orgName = activeName(connection, scope);
      if (orgName == null) {
        return NeoResponse.error(403, "The current organization is unavailable");
      }
      if (write) {
        NeoResponse refusal = save(request, connection, scope, context.getUser().getId());
        if (refusal != null) {
          return refusal;
        }
      }
      JSONObject reply = read(connection, scope, offset, orgName);
      if (write) {
        OBDal.getInstance().commitAndClose();
      }
      return NeoResponse.ok(reply);
    } catch (JSONException | InboundMimeMessage.Rejected | IllegalArgumentException e) {
      OBDal.getInstance().rollbackAndClose();
      return NeoResponse.error(400, "Invalid invoice mail settings");
    } catch (InboundMailStore.AliasTaken e) {
      OBDal.getInstance().rollbackAndClose();
      return NeoResponse.error(409, new JSONObject(java.util.Map.of(
          "code", "alias_taken", "message", "This email address is unavailable")));
    } catch (SQLException e) {
      OBDal.getInstance().rollbackAndClose();
      LOG.warn("Could not access invoice mail settings ({})", e.getClass().getSimpleName());
      return NeoResponse.error(500, "Invoice mail settings are unavailable");
    }
  }

  static int historyOffset(String parameter) {
    int offset = parameter == null ? 0 : Integer.parseInt(parameter);
    if (offset < 0) {
      throw new IllegalArgumentException("Invalid history offset");
    }
    return offset;
  }

  private static String domain() {
    return GoRuntimeProperties.readValue("etendo.go.inbound.mail.domain",
        "ETGO_INBOUND_MAIL_DOMAIN", "").trim().toLowerCase(Locale.ROOT);
  }

  static boolean authorized(OBContext context, String selected, boolean write) {
    if (!admin(context) || context.getCurrentOrganization() == null) {
      return false;
    }
    String current = context.getCurrentOrganization().getId();
    return current != null && !"0".equals(current)
        && (selected == null ? !write : current.equals(selected))
        && context.getWritableOrganizations().contains(current);
  }

  private static boolean admin(OBContext context) {
    return context != null && context.getCurrentClient() != null
        && !"0".equals(context.getCurrentClient().getId()) && context.getRole() != null
        && NeoAccessHelper.isAdminOrClientAdmin(context.getRole());
  }

  private static String activeName(Connection connection, Organization scope) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(
        "SELECT name FROM ad_org WHERE ad_client_id = ? AND ad_org_id = ? AND isactive = 'Y'")) {
      bindScope(statement, scope, 1);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private NeoResponse save(HttpServletRequest request, Connection connection, Organization scope,
      String actor) throws IOException, SQLException, JSONException, InboundMimeMessage.Rejected {
    byte[] raw = request.getInputStream().readNBytes(MAX_BODY + 1);
    if (raw.length > MAX_BODY) {
      return NeoResponse.error(413, "Invoice mail settings exceed the request limit");
    }
    JSONObject body = new JSONObject(new String(raw, StandardCharsets.UTF_8));
    if (!(body.opt(ENABLED) instanceof Boolean)) {
      return NeoResponse.error(400, "enabled must be a boolean");
    }
    String senders = normalizeSenders(body.getJSONArray(SENDERS));
    boolean enabled = body.getBoolean(ENABLED);
    if (enabled || body.has(LOCAL_PART)) {
      if (body.has(LOCAL_PART) && !(body.opt(LOCAL_PART) instanceof String)) {
        throw new IllegalArgumentException("Invalid local part");
      }
      String domain = domain();
      if (domain.isEmpty()) {
        return NeoResponse.error(409, "Organization email is unavailable in this environment");
      }
      new InboundMailStore().enableAlias(connection, scope, domain, body.optString(LOCAL_PART, null));
    }
    updateSettings(connection, scope, actor, enabled, senders);
    return null;
  }

  static void updateSettings(Connection connection, Organization scope, String actor,
      boolean enabled, String senders) throws SQLException {
    // The update holds the alias lock through identity creation and the caller's commit.
    try (PreparedStatement statement = connection.prepareStatement("""
        UPDATE etgo_mail_alias SET isactive = ?, invoice_senders = ?, updatedby = ?, updated = now()
         WHERE ad_client_id = ? AND ad_org_id = ?
        RETURNING invoice_user_id
        """)) {
      statement.setString(1, enabled ? "Y" : "N");
      statement.setString(2, senders);
      statement.setString(3, actor);
      bindScope(statement, scope, 4);
      try (ResultSet rows = statement.executeQuery()) {
        if (!enabled) {
          return;
        }
        if (!rows.next()) {
          throw new SQLException("Missing invoice mail alias during activation");
        }
        if (rows.getString(1) != null) {
          // An existing identity may have been suspended deliberately.
          return;
        }
      }
    }
    InvoiceMailIdentity.createAndAssign(connection, scope, actor);
  }

  static String normalizeSenders(JSONArray input)
      throws JSONException, InboundMimeMessage.Rejected {
    if (input.length() > MAX_SENDERS) {
      throw new IllegalArgumentException("Too many permitted senders");
    }
    Set<String> senders = new LinkedHashSet<>();
    for (int i = 0; i < input.length(); i++) {
      if (!(input.get(i) instanceof String value)) {
        throw new IllegalArgumentException("Sender must be a mailbox");
      }
      senders.add(InboundMimeMessage.mailbox(value.trim()));
    }
    return new JSONArray(senders).toString();
  }

  private static JSONObject read(Connection connection, Organization scope, int offset,
      String orgName)
      throws SQLException, JSONException {
    String domain = domain();
    JSONObject settings = new JSONObject().put("orgId", scope.orgId()).put(ENABLED, false)
        .put("domain", domain).put(ADDRESS, JSONObject.NULL).put("deliveryReady", false)
        .put(SENDERS, new JSONArray());
    try (PreparedStatement statement = connection.prepareStatement("""
        SELECT alias.address, alias.isactive, alias.invoice_senders,
               identity.ad_user_id IS NOT NULL
          FROM etgo_mail_alias alias
          LEFT JOIN ad_user identity ON identity.ad_user_id = alias.invoice_user_id
                                   AND identity.ad_client_id = alias.ad_client_id
                                   AND identity.isactive = 'Y'
         WHERE alias.ad_client_id = ? AND alias.ad_org_id = ?
        """)) {
      bindScope(statement, scope, 1);
      try (ResultSet rows = statement.executeQuery()) {
        if (rows.next()) {
          String senders = rows.getString(3);
          settings.put(ADDRESS, rows.getString(1)).put(ENABLED, "Y".equals(rows.getString(2)))
              .put("deliveryReady", rows.getBoolean(4))
              .put(SENDERS, senders == null ? new JSONArray() : new JSONArray(senders));
        }
      }
    }
    settings.put("orgName", orgName);
    if (!domain.isEmpty() && settings.isNull(ADDRESS)) {
      settings.put("suggestedLocalPart",
          InboundMailStore.suggestion(connection, scope, domain, orgName));
    }
    return history(connection, scope, settings, offset);
  }

  static JSONObject history(Connection connection, Organization scope,
      JSONObject settings, int offset)
      throws SQLException, JSONException {
    JSONArray history = new JSONArray();
    boolean hasMore = false;
    String environment = GoRuntimeProperties.readValue("etendo.go.inbound.mail.environment",
        "ETGO_INBOUND_MAIL_ENVIRONMENT", "").trim();
    try (PreparedStatement statement = connection.prepareStatement("""
        SELECT ses_message_id, created, receipt_state, invoice_sender, invoice_reason, invoice_results
          FROM etgo_mail_receipt
         WHERE ad_client_id = ? AND ad_org_id = ? AND environment_key = ?
         ORDER BY created DESC, etgo_mail_receipt_id DESC LIMIT 51 OFFSET ?
        """)) {
      bindScope(statement, scope, 1);
      statement.setString(3, environment);
      statement.setInt(4, offset);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          if (history.length() == 50) {
            hasMore = true;
            break;
          }
          String results = rows.getString(6);
          history.put(new JSONObject().put("id", rows.getString(1))
              .put("receivedAt", rows.getTimestamp(2).toInstant().toString())
              .put("state", rows.getString(3)).put("sender", rows.getString(4))
              .put("reason", rows.getString(5))
              .put("attachments", results == null ? new JSONArray() : new JSONArray(results)));
        }
      }
    }
    return settings.put("history", history).put("historyOffset", offset).put("hasMore", hasMore);
  }

  private static void bindScope(PreparedStatement statement, Organization scope, int offset)
      throws SQLException {
    statement.setString(offset, scope.clientId());
    statement.setString(offset + 1, scope.orgId());
  }
}
