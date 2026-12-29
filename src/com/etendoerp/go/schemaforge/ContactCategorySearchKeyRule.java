/*
 *************************************************************************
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
 *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import javax.servlet.http.HttpServletResponse;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.model.common.businesspartner.Category;

import com.etendoerp.go.schemaforge.handlers.ContactTypeRules;

/**
 * ETP-6921: the search key of a contact category ({@code C_BP_Group}) is unique per client and
 * organization (constraint {@code C_BP_GROUP_VALUE}). Without this rule a repeated key reached the
 * database and Hibernate logged the violation as an error. This pre-hook rule refuses it before
 * any INSERT or UPDATE.
 *
 * <p>Called only from {@code BusinessPartnerCategoryHandler}, so it applies on every channel that
 * resolves that customization, and it does not depend on the {@code contact-category-type}
 * feature flag.
 *
 * <ul>
 *   <li>It compares exactly as the constraint does: case-sensitive, untrimmed (the value is
 *       persisted as sent), and inactive categories count.</li>
 *   <li><b>Create</b>: the organization is the one the create will default
 *       ({@link NeoTargetOrganization}).</li>
 *   <li><b>Update</b>: judged only when the body carries a search key other than the stored one,
 *       against the stored organization.</li>
 * </ul>
 *
 * <p>A concurrent insert between this check and the write still ends in the generic 409
 * {@code duplicate_key} of the constraint.
 */
public final class ContactCategorySearchKeyRule {

  private static final Logger log = LogManager.getLogger(ContactCategorySearchKeyRule.class);

  /** Catalog key (no {@code AD_MESSAGE} row): another category already uses the search key. */
  public static final String MSG_DUPLICATE = "ETGO_BPGroupSearchKeyDuplicate";
  /** Same, when the category that uses it is inactive. */
  public static final String MSG_DUPLICATE_INACTIVE = "ETGO_BPGroupSearchKeyDuplicateInactive";

  private ContactCategorySearchKeyRule() {
  }

  /**
   * Refuses a category write whose search key another category already uses.
   *
   * @param ctx the request context
   * @return a 409 {@code duplicate_key} naming {@code searchKey}, or {@code null} to continue
   *     (also for any request that is not a CRUD write of the search key)
   * @throws JSONException if the body cannot be read or the refusal built
   */
  public static NeoResponse validate(NeoContext ctx) throws JSONException {
    if (!ContactTypeRules.isCrudWrite(ctx)) {
      return null;
    }
    JSONObject body = ContactIdentityRules.persistedSection(ctx.getRequestBody());
    if (!body.has(ContactCategoryRequiredFields.FIELD_SEARCH_KEY)
        || body.isNull(ContactCategoryRequiredFields.FIELD_SEARCH_KEY)) {
      return null;
    }
    String searchKey = String.valueOf(body.get(ContactCategoryRequiredFields.FIELD_SEARCH_KEY));
    Category existing = ContactTypeRules.isCreate(ctx)
        ? findForCreate(ctx, body, searchKey)
        : findForUpdate(ctx.getRecordId(), searchKey);
    return existing == null ? null : refusal(existing);
  }

  private static Category findForCreate(NeoContext ctx, JSONObject body, String searchKey)
      throws JSONException {
    String orgId = NeoTargetOrganization.ofCreate(body, ctx);
    if (orgId == null) {
      log.debug("Search key uniqueness not checked: the organization of the new category could not"
          + " be resolved");
      return null;
    }
    String clientId = OBContext.getOBContext().getCurrentClient().getId();
    return findBySearchKey(clientId, orgId, searchKey, null);
  }

  private static Category findForUpdate(String recordId, String searchKey) {
    if (recordId == null) {
      return null;
    }
    Category stored = OBDal.getInstance().get(Category.class, recordId);
    // Unknown id: the generic CRUD answers that. Same key: nothing changes.
    if (stored == null || searchKey.equals(stored.getSearchKey())) {
      return null;
    }
    return findBySearchKey(stored.getClient().getId(), stored.getOrganization().getId(), searchKey,
        recordId);
  }

  /**
   * The category of {@code clientId} in organization {@code orgId} with exactly that search key,
   * active or not: the unique constraint ignores both readability and the active flag.
   *
   * @param clientId  the client, always restricted explicitly
   * @param orgId     the organization
   * @param searchKey the search key, compared as stored
   * @param excludeId the record being updated, or {@code null}
   * @return the category, or {@code null}
   */
  public static Category findBySearchKey(String clientId, String orgId, String searchKey,
      String excludeId) {
    StringBuilder where = new StringBuilder("as c where c.client.id = :clientId")
        .append(" and c.organization.id = :orgId")
        .append(" and c.searchKey = :searchKey");
    if (excludeId != null) {
      where.append(" and c.id <> :excludeId");
    }
    OBQuery<Category> query = OBDal.getInstance().createQuery(Category.class, where.toString());
    query.setFilterOnReadableClients(false);
    query.setFilterOnReadableOrganization(false);
    query.setFilterOnActive(false);
    query.setNamedParameter("clientId", clientId);
    query.setNamedParameter("orgId", orgId);
    query.setNamedParameter("searchKey", searchKey);
    if (excludeId != null) {
      query.setNamedParameter("excludeId", excludeId);
    }
    query.setMaxResult(1);
    return query.uniqueResult();
  }

  private static NeoResponse refusal(Category existing) throws JSONException {
    boolean active = Boolean.TRUE.equals(existing.isActive());
    String key = active ? MSG_DUPLICATE : MSG_DUPLICATE_INACTIVE;
    JSONObject params = new JSONObject()
        .put("categoryId", existing.getId())
        .put("categoryName", existing.getName())
        .put("categorySearchKey", existing.getSearchKey())
        .put("categoryActive", active);
    String hint = (active
        ? "Use the existing contact category '" + existing.getId() + "' instead of creating a new one"
        : "Reactivate the existing contact category '" + existing.getId() + "' (active=true)")
        + ", or send a different searchKey.";
    return NeoResponse.ensureTopLevelMessage(NeoFieldRefusals.of(HttpServletResponse.SC_CONFLICT,
        ContactCategoryRequiredFields.FIELD_SEARCH_KEY, NeoErrorClassifier.CODE_DUPLICATE_KEY, key,
        NeoMessageText.text(key), params, hint));
  }
}
