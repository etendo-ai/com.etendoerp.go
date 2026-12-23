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
 * All portions are Copyright © 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import org.apache.commons.lang3.StringUtils;
import org.openbravo.base.exception.OBSecurityException;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.financialmgmt.payment.PaymentExecutionProcess;
import org.openbravo.model.financialmgmt.payment.PaymentExecutionProcessParameter;

/**
 * The write path of the client's remittance setup in organization {@code 0}: the scope its writes
 * run in ({@link #writeClientSetup}), the lock that serializes them and the «In Remittance»
 * execution process. {@link RemittanceSepaProvisioning} decides what to provision.
 */
final class RemittanceClientSetupWrites {

  private static final String PARAM_TYPE_IN = "IN";
  private static final String INPUT_CHECK = "CHECK";
  private static final String Q_CLIENT = "client";

  private RemittanceClientSetupWrites() {
  }

  /**
   * ETP-6933 — runs {@code writes}, which create or complete the setup rows of {@code client} in
   * organization {@code 0}, without the organization/client write check, and flushes them inside
   * that scope. {@code setAdminMode(true)} keeps that check, so a role whose writable organizations
   * do not include {@code 0} could not provision its own tenant.
   *
   * <p>Lifting it also drops the client check, hence two safeguards: the client must be the one of
   * the context whenever the caller was subject to that check (a System context, as in the
   * onboarding, is not), and whatever the caller left pending is flushed first, still under the
   * caller's own checks.
   *
   * @param client the tenant every row in {@code writes} belongs to
   * @param writes the writes, limited to the client's setup rows
   * @throws OBSecurityException when {@code client} is not the current tenant
   */
  static void writeClientSetup(Client client, Runnable writes) {
    OBContext context = OBContext.getOBContext();
    if (context != null && context.doOrgClientAccessCheck()
        && !StringUtils.equals(client.getId(), context.getCurrentClient().getId())) {
      throw new OBSecurityException("The remittance setup of client " + client.getId()
          + " cannot be written from client " + context.getCurrentClient().getId());
    }
    OBDal.getInstance().flush();
    OBContext.setAdminMode(false);
    try {
      writes.run();
      OBDal.getInstance().flush();
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * Serializes the provisioning of one client: a PostgreSQL transaction-level advisory lock keyed on
   * the client, released at commit or rollback. Two first-time enables of the same client (two
   * accounts saved at once) would otherwise both see nothing, both insert, and the second would
   * either duplicate the methods and types or hit {@code c_doctype_name}. With the lock the second
   * waits for the first to commit and its lookups then find the committed rows. {@code
   * com.etendoerp.go} targets PostgreSQL only.
   */
  static void lockClient(Client client) {
    OBDal.getInstance().getSession()
        .createNativeQuery("select 1 from (select pg_advisory_xact_lock(hashtext(:key))) as l")
        .setParameter("key", "etgo-remittance-provisioning:" + client.getId())
        .getSingleResult();
  }

  static PaymentExecutionProcess ensureExecutionProcess(Client client, Organization star) {
    OBQuery<PaymentExecutionProcess> query = OBDal.getInstance().createQuery(
        PaymentExecutionProcess.class,
        "as p where p.client.id = :client and p.javaClassName = :className order by p.creationDate");
    query.setNamedParameter(Q_CLIENT, client.getId());
    query.setNamedParameter("className", RemittanceSepaProvisioning.IN_REMITTANCE_CLASS);
    query.setFilterOnReadableClients(false);
    query.setFilterOnReadableOrganization(false);
    query.setFilterOnActive(false);
    query.setMaxResult(1);
    PaymentExecutionProcess existing = query.uniqueResult();
    if (existing != null) {
      return existing;
    }
    PaymentExecutionProcess process = OBProvider.getInstance().get(PaymentExecutionProcess.class);
    process.setNewOBObject(true);
    process.setClient(client);
    process.setOrganization(star);
    process.setName("In Remittance");
    process.setDescription("It creates remittances for selected payments.");
    process.setJavaClassName(RemittanceSepaProvisioning.IN_REMITTANCE_CLASS);
    OBDal.getInstance().save(process);
    saveExecutionParameter(process, "Include in existing remittance or create a new one", 10L, "Y",
        "IsInRemittance");
    saveExecutionParameter(process, "Write off total amount", 20L, "N", "IsWriteOff");
    return process;
  }

  private static void saveExecutionParameter(PaymentExecutionProcess process, String name,
      long sequence, String defaultFlag, String searchKey) {
    PaymentExecutionProcessParameter parameter =
        OBProvider.getInstance().get(PaymentExecutionProcessParameter.class);
    parameter.setNewOBObject(true);
    parameter.setClient(process.getClient());
    parameter.setOrganization(process.getOrganization());
    parameter.setPaymentExecutionProcess(process);
    parameter.setName(name);
    parameter.setSequenceNumber(sequence);
    parameter.setInputType(INPUT_CHECK);
    parameter.setMandatory(true);
    parameter.setDefaultValueForFlag(defaultFlag);
    parameter.setParameterType(PARAM_TYPE_IN);
    parameter.setSearchKey(searchKey);
    OBDal.getInstance().save(parameter);
  }
}
