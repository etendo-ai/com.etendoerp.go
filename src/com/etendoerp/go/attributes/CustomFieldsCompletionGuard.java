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

package com.etendoerp.go.attributes;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import javax.enterprise.context.Dependent;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hibernate.query.Query;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.ui.Tab;

import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoRecordProcessGuard;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * ETP-6693: a record cannot be completed while an active mandatory custom field of its window has no value.
 *
 * <p>Only windows with a lock rule are completed: a {@link CustomFieldLock#DOCUMENT} window when its DocAction
 * {@code CO} runs, a {@link CustomFieldLock#PROCESSED} window when the button its allowlist entry declares runs
 * ({@link CustomFieldTargets#completionButton}). The window is resolved structurally: the definitions on the record's
 * table, grouped by their window, and the record's membership by the window's header-tab where clause. Only while
 * the record is still editable: a void, a reactivation or any process of a closed record is never checked.</p>
 *
 * <p>Answered 422 {@code business_rule} ({@value ConfigurableAttributeRules#MSG_MANDATORY_MISSING}) listing the
 * missing fields, the first in {@code error.field}. Off with the {@code custom-fields} flag. Documents that other
 * documents generate (invoices from orders, shipments and returns) are processed without this check, on purpose.</p>
 */
@Dependent
public class CustomFieldsCompletionGuard implements NeoRecordProcessGuard {

  private static final Logger log = LogManager.getLogger(CustomFieldsCompletionGuard.class);
  private static final String DOC_ACTION_COMPLETE = "CO";
  private static final String NAME_SEPARATOR = ", ";

  @Override
  public boolean isActive() {
    return CustomFieldsFlag.isEnabled();
  }

  @Override
  public Refusal beforeDocAction(Tab tab, String recordId, String docAction) {
    if (!DOC_ACTION_COMPLETE.equals(docAction)) {
      return null;
    }
    return refusal(tab, recordId, spec -> CustomFieldTargets.lock(spec) == CustomFieldLock.DOCUMENT);
  }

  @Override
  public Refusal beforeButton(Tab tab, String recordId, String buttonColumn) {
    return refusal(tab, recordId, spec -> CustomFieldTargets.lock(spec) == CustomFieldLock.PROCESSED
        && buttonColumn.equalsIgnoreCase(CustomFieldTargets.completionButton(spec)));
  }

  /**
   * The refusal for the first window of the record's table that completes this way, holds the record, and leaves a
   * mandatory field empty.
   *
   * @param completes whether a window (spec name) completes its records through the process about to run
   */
  private static Refusal refusal(Tab tab, String recordId, Predicate<String> completes) {
    if (tab == null || tab.getTable() == null || recordId == null || !CustomFieldsFlag.isEnabled()) {
      return null;
    }
    Table table = tab.getTable();
    String clientId = OBContext.getOBContext().getCurrentClient().getId();
    List<String> orgs = AttributeTargetResolver.readableOrganizations();
    Map<SFSpec, List<ETGOAttrDef>> byWindow = mandatoryByWindow(table, clientId, orgs);
    if (byWindow.isEmpty()) {
      return null;
    }
    // A batch may have written values earlier in this transaction; the session flushes only on commit. A pending
    // invalid write surfaces here as an exception that the runner propagates: the process fails, it never runs.
    OBDal.getInstance().flush();
    for (Map.Entry<SFSpec, List<ETGOAttrDef>> window : byWindow.entrySet()) {
      SFSpec spec = window.getKey();
      if (!CustomFieldTargets.isAllowed(spec) || !completes.test(spec.getName())) {
        continue;
      }
      List<ETGOAttrDef> missing = missingInWindow(spec, table, recordId, clientId, orgs, window.getValue());
      if (!missing.isEmpty()) {
        String names = missing.stream().map(ETGOAttrDef::getName).collect(Collectors.joining(NAME_SEPARATOR));
        return new Refusal(ConfigurableAttributeRules.MSG_MANDATORY_MISSING,
            NeoMessageText.text(ConfigurableAttributeRules.MSG_MANDATORY_MISSING, (Object) names), missing.get(0).getId());
      }
    }
    return null;
  }

  /** The mandatory fields of {@code spec} the record lacks, or none when the record is not one of the window's. */
  private static List<ETGOAttrDef> missingInWindow(SFSpec spec, Table table, String recordId, String clientId,
      List<String> orgs, List<ETGOAttrDef> definitions) {
    String windowFilter;
    try {
      windowFilter = CustomFieldTargets.windowFilter(spec);
    } catch (OBException e) {
      // The window's values cannot be written either (fail closed there); there is nothing to check here.
      log.warn("Mandatory custom fields not checked on window {}: {}", spec.getName(), e.getMessage());
      return List.of();
    }
    BaseOBObject targetRecord = AttributeTargetResolver.findTargetRecord(table, recordId, clientId, orgs, windowFilter);
    if (targetRecord == null
        || !AttributeTargetResolver.isEditable(targetRecord, CustomFieldTargets.lock(spec.getName()))) {
      return List.of();
    }
    return CustomFieldMandatory.missing(definitions, recordId, clientId, Set.of());
  }

  /** The active mandatory definitions on the table, of the client, by window, each in display order. */
  private static Map<SFSpec, List<ETGOAttrDef>> mandatoryByWindow(Table table, String clientId, List<String> orgs) {
    Query<ETGOAttrDef> query = OBDal.getInstance().getSession().createQuery(
        "select d from ETGO_AttrDef d where d." + ETGOAttrDef.PROPERTY_TABLE + ".id = :table"
            + " and d.client.id = :client and d.organization.id in (:orgs)"
            + " and d.active = true and d." + ETGOAttrDef.PROPERTY_MANDATORY + " = true"
            + " order by d.sequenceNumber, d.name, d.id",
        ETGOAttrDef.class);
    query.setParameter("table", table.getId());
    query.setParameter("client", clientId);
    query.setParameterList("orgs", orgs);
    Map<SFSpec, List<ETGOAttrDef>> result = new LinkedHashMap<>();
    for (ETGOAttrDef definition : query.list()) {
      if (definition.getSpec() != null) {
        result.computeIfAbsent(definition.getSpec(), spec -> new ArrayList<>()).add(definition);
      }
    }
    return result;
  }
}
