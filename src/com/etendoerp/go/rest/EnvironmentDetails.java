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
package com.etendoerp.go.rest;

import java.util.List;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.query.NativeQuery;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.Role;
import org.openbravo.model.ad.access.User;

import com.etendoerp.go.payment.SubscriptionService;
import com.etendoerp.go.schemaforge.data.Plan;
import com.etendoerp.go.schemaforge.data.Subscription;
import com.etendoerp.go.schemaforge.util.OwnerSupport;
import com.etendoerp.go.usage.TenantSeatCounter;

/**
 * ETP-5734 — the per-company details the "Mis empresas" page shows, appended to a
 * {@code GET /sws/go/environments?details=true} entry.
 *
 * <p>Opt-in on purpose: the plain environment list is read on every app load (side menu, top bar,
 * plan resolution), and each detail costs extra queries per tenant. Only the page that renders
 * them asks for them.
 *
 * <p>What is appended depends on the account's relationship with the company:
 * <ul>
 *   <li>Owner: {@code userCount}, and the catalog plan of the company's open subscription —
 *       {@code planName}, {@code planDisplayPrice}, {@code planCurrency} and
 *       {@code planBillingInterval} (ETP-6731) — so each row names the plan and what it costs.
 *       Read from {@code ETGO_SUBSCRIPTION} and {@code ETGO_PLAN}, never from Stripe: the list
 *       makes no provider call per company. A company with no open subscription, or whose plan
 *       has no catalog price, gets none of the four.</li>
 *   <li>Invited: {@code ownerName} and the account's role in that company — {@code roleName},
 *       {@code roleIsClientAdmin} and {@code roleTemplateNames}, the same three inputs the web
 *       client's user menu already turns into a localized role label (ETP-5329).</li>
 * </ul>
 *
 * <p>Every detail is best effort: a failure is logged and leaves the field out, so the company is
 * still listed and can still be entered.
 */
final class EnvironmentDetails {

  private static final Logger log = LogManager.getLogger(EnvironmentDetails.class);

  static final String FIELD_USER_COUNT = "userCount";
  static final String FIELD_OWNER_NAME = "ownerName";
  static final String FIELD_ROLE_NAME = "roleName";
  static final String FIELD_ROLE_IS_CLIENT_ADMIN = "roleIsClientAdmin";
  static final String FIELD_ROLE_TEMPLATE_NAMES = "roleTemplateNames";
  static final String FIELD_PLAN_NAME = "planName";
  static final String FIELD_PLAN_DISPLAY_PRICE = "planDisplayPrice";
  static final String FIELD_PLAN_CURRENCY = "planCurrency";
  static final String FIELD_PLAN_BILLING_INTERVAL = "planBillingInterval";

  /**
   * Counts the client's seats, with the plan's own rule ({@link TenantSeatCounter#SEAT_CONDITION}):
   * active users that are the tenant owner or hold an invitation that was not revoked. A
   * business-partner contact never counts (ETP-5411), and since ETP-6733 neither does a user whose
   * invitations were all revoked, so the column matches what the user limit counts.
   */
  private static final String SQL_COUNT_USERS = "SELECT count(*) FROM ad_user u "
      + "WHERE u.ad_client_id = :clientId AND u.isactive = 'Y'"
      + TenantSeatCounter.SEAT_CONDITION;

  private EnvironmentDetails() {
  }

  /**
   * Builds the details for one company. The caller merges them into every entry of that company
   * (one per organization), so they are computed once per client.
   *
   * @param clientId the company's {@code AD_Client_ID}
   * @param environmentUser the account's {@code AD_User} in that company
   * @param owner whether the account owns the company
   * @return the detail fields, never {@code null}
   */
  static JSONObject resolve(String clientId, User environmentUser, boolean owner) {
    return resolve(clientId, environmentUser, owner, new SubscriptionService());
  }

  /**
   * {@link #resolve(String, User, boolean)} with the subscription lookup supplied, for tests.
   */
  static JSONObject resolve(String clientId, User environmentUser, boolean owner,
      SubscriptionService subscriptions) {
    JSONObject details = new JSONObject();
    if (owner) {
      putUserCount(details, clientId);
      putPlan(details, clientId, subscriptions);
    } else {
      putOwnerName(details, clientId);
      putRole(details, environmentUser);
    }
    return details;
  }

  /**
   * Copies every field of {@code details} into {@code env}.
   *
   * @param env the environment entry being built
   * @param details the output of {@link #resolve}
   * @throws JSONException when a value cannot be written
   */
  static void merge(JSONObject env, JSONObject details) throws JSONException {
    JSONArray names = details.names();
    if (names == null) {
      return;
    }
    for (int i = 0; i < names.length(); i++) {
      String name = names.getString(i);
      env.put(name, details.get(name));
    }
  }

  private static void putUserCount(JSONObject details, String clientId) {
    try {
      NativeQuery<?> query = OBDal.getInstance().getSession().createNativeQuery(SQL_COUNT_USERS);
      query.setParameter("clientId", clientId);
      Object count = query.uniqueResult();
      if (count instanceof Number) {
        details.put(FIELD_USER_COUNT, ((Number) count).intValue());
      }
    } catch (RuntimeException | JSONException e) {
      log.warn("Could not count the users of client {}", clientId, e);
    }
  }

  /**
   * ETP-6731 — the catalog plan of the company's open subscription and its display price. All
   * four fields or none: a price without its currency or interval could not be rendered. The plan
   * row is read in admin mode, as {@code ETGO_PLAN} lives at client {@code 0} and the account's
   * role need not read it.
   */
  private static void putPlan(JSONObject details, String clientId,
      SubscriptionService subscriptions) {
    OBContext.setAdminMode(true);
    try {
      Optional<Subscription> open = subscriptions.findOpen(clientId);
      Plan plan = open.map(Subscription::getPlan).orElse(null);
      if (plan == null || plan.getDisplayPrice() == null
          || StringUtils.isBlank(plan.getCurrencyCode())
          || StringUtils.isBlank(plan.getBillingInterval())) {
        return;
      }
      JSONObject planFields = new JSONObject();
      planFields.put(FIELD_PLAN_NAME, StringUtils.defaultString(plan.getName()));
      planFields.put(FIELD_PLAN_DISPLAY_PRICE, plan.getDisplayPrice().toPlainString());
      planFields.put(FIELD_PLAN_CURRENCY, plan.getCurrencyCode());
      planFields.put(FIELD_PLAN_BILLING_INTERVAL, plan.getBillingInterval());
      merge(details, planFields);
    } catch (RuntimeException | JSONException e) {
      log.warn("Could not resolve the plan of client {}", clientId, e);
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private static void putOwnerName(JSONObject details, String clientId) {
    try {
      String ownerId = OwnerSupport.findOwnerUserId(clientId);
      User owner = ownerId == null ? null : OBDal.getInstance().get(User.class, ownerId);
      if (owner != null && owner.getName() != null) {
        details.put(FIELD_OWNER_NAME, owner.getName());
      }
    } catch (RuntimeException | JSONException e) {
      log.warn("Could not resolve the owner of client {}", clientId, e);
    }
  }

  private static void putRole(JSONObject details, User environmentUser) {
    try {
      Role role = environmentUser.getDefaultRole();
      if (role == null) {
        return;
      }
      details.put(FIELD_ROLE_NAME, role.getName());
      details.put(FIELD_ROLE_IS_CLIENT_ADMIN, Boolean.TRUE.equals(role.isClientAdmin()));
      List<String> templateNames =
          EtendoGoJwtSupport.resolveEffectiveRoleNames(environmentUser.getId());
      details.put(FIELD_ROLE_TEMPLATE_NAMES, new JSONArray(templateNames));
    } catch (RuntimeException | JSONException e) {
      log.warn("Could not resolve the role of user {}", environmentUser.getId(), e);
    }
  }
}
