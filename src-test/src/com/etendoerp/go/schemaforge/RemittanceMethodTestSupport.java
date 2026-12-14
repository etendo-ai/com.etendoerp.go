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

package com.etendoerp.go.schemaforge;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.module.remittance.RemittanceTypeParameter;

/**
 * Stubs the remittance-method lookup behind {@link RemittanceSepaProvisioning#isRemittanceMethod}
 * for the payment tests (ETP-6247, CP-54).
 *
 * <p>Every payment path that registers, confirms or lists payment methods now asks whether a
 * method belongs to a remittance, which is a DAL query on {@code RemittanceTypeParameter}. The mocked
 * {@link OBDal} of those tests answers {@code null} to {@code createQuery}, so each class needs the
 * same chain; it lives here once instead of being rebuilt in each.
 */
public final class RemittanceMethodTestSupport {

  private RemittanceMethodTestSupport() {
  }

  /**
   * Makes {@code isRemittanceMethod(method)} true exactly for the methods whose id is in
   * {@code remittanceMethodIds}.
   *
   * @param dal                the mocked DAL
   * @param remittanceMethodIds ids of the methods a remittance type points at; empty for none
   */
  @SuppressWarnings("unchecked")
  public static void stub(OBDal dal, Set<String> remittanceMethodIds) {
    OBQuery<RemittanceTypeParameter> query = mock(OBQuery.class);
    AtomicReference<Object> askedMethod = new AtomicReference<>();
    when(dal.createQuery(eq(RemittanceTypeParameter.class), anyString())).thenReturn(query);
    doAnswer(inv -> {
      if ("method".equals(inv.getArgument(0))) {
        askedMethod.set(inv.getArgument(1));
      }
      return null;
    }).when(query).setNamedParameter(anyString(), any());
    when(query.uniqueResult()).thenAnswer(inv -> remittanceMethodIds.contains(askedMethod.get())
        ? mock(RemittanceTypeParameter.class) : null);
  }
}
